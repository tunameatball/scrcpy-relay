package io.github.tunameatball.scrcpyrelay.audio

import io.github.tunameatball.scrcpyrelay.quietly
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.log.Bg
import io.github.tunameatball.scrcpyrelay.scrcpy.VideoPacket
import io.github.tunameatball.scrcpyrelay.stats.StallLimiter
import java.nio.ByteOrder

/**
 * 한 세션의 소리(0.1.22): 소리 소켓 → MediaCodec(FLAC·Opus) → [AudioRegulator] → AudioTrack(LOW_LATENCY, USAGE_GAME, 48k 스테레오).
 * raw 면 MediaCodec 없이 PCM 을 바로 [AudioRegulator] 로 넣는다. 지터 목표·맞추기는 같다.
 * 읽기·디코딩 스레드와 재생 스레드 둘, 모두 Bg 로 받는다. 무엇이 실패해도 영상 세션은 그대로 간다(`Audio disabled reason=…` 한 줄).
 * 영상을 소리에 맞춰 늦추지 않는다 — 맞추기는 소리 쪽에서만 한다.
 */
class AudioPlayer(
    /** 소리 입력(tcp-relay 는 바이트 스트림, udp 는 중계기 패킷). */
    private val source: io.github.tunameatball.scrcpyrelay.scrcpy.AudioIn,
    private val avSync: AvSync,
    /** 지금 목표 버퍼(ms). 시작은 Wi-Fi 50·셀룰러 70(TargetController.initialFor), 그 뒤 TargetController 가 옮긴다. 재생 스레드가 자주 읽는다. */
    private val targetMs: () -> Int,
    /** 폰 소리 상태 한 토막(Audio out 줄, track_gain 을 받아). */
    private val soundInfo: (trackGain: Float) -> String = { "-" },
    /** 하드웨어 한 번 분량(프레임, AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER). 모르면 null. */
    private val burstFrames: Int? = null,
    /** 폰 기본 출력 샘플레이트(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE). 모르면 null. route 줄에만 쓴다. */
    private val outSampleRate: Int? = null,
) {
    /** on(재생 중·준비 중) 또는 disabled. */
    @Volatile var state = "on"; private set
    @Volatile private var closed = false
    private val targetCtl = TargetController(targetMs())
    private val regulator = AudioRegulator(targetCtl.targetMs)
    private val gaps = GapWindow()
    /** 앱 소리 크기를 바꿀 때 20ms 동안 고르게(딸깍 없이, 웹과 같게). */
    private val gainRamp = GainRamp(SAMPLE_RATE * GAIN_RAMP_MS / 1000)
    private val underrunJudge = UnderrunJudge()
    private var codec: MediaCodec? = null
    /** 서버가 알린 소리 코덱(로그 codec=, 요약 aud_codec=). */
    @Volatile private var codecName = "-"
    @Volatile private var codecCode = 0
    // 디코드 시간(0.6.0, aud_dec_us_avg): 넣은 pts → 나온 시각.
    private val decIn = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private var winDecUsSum = 0L
    private var winHoldMs = 0L
    private var winTrackUnderruns = 0
    @Volatile private var lastShortTrackMs = -1
    private var winDecN = 0
    @Volatile private var track: AudioTrack? = null
    private var playThread: Thread? = null
    private val t0 = SystemClock.elapsedRealtime()
    private val logLimit = StallLimiter(max = 5, windowMs = 5_000)

    /** drop·underrun 줄은 5초에 5줄까지. 줄에 세션 누계를 넣고, 앞 창에서 줄을 못 남긴 수를 붙인다(셈과 줄을 맞춰 보려고). */
    private fun eventLine(nowMs: Long, text: () -> String) {
        val (ok, suppressed) = logLimit.allow(nowMs)
        if (ok) AppLog.i("Audio", text() + if (suppressed > 0) " suppressed_prev=$suppressed" else "")
    }

    // 창(5초 Stats) 셈과 세션 셈
    @Volatile private var bytes = 0L
    private var winBytes = 0L
    private var winDropFrames = 0L
    private var winUnderruns = 0
    private val avSamples = ArrayList<Int>()
    private var winAvSum = 0L
    private var winAvN = 0
    private var winRmsSum = 0.0
    private var winRmsN = 0
    private val judge = AvJudge()
    @Volatile private var startedAtMs = 0L
    private var winVideoHold = 0
    private var avFixes = 0
    private var winInFrames = 0L
    private var winOutFrames = 0L
    private var winGapMax = 0L
    private var lastArrivalUs = 0L
    private val lock = Any()
    // 출력 지연(0.1.25): 써 넣은 프레임 − 실제 재생된 프레임(AudioTrack.getTimestamp). 지터 버퍼(aud_buf_ms)와 따로 본다.
    private var winPlayLatSum = 0L
    private var winPlayLatN = 0
    private var winPlayLatMax = 0
    private var winTrackQSum = 0L
    private var winTrackQN = 0
    private val playLatSession = io.github.tunameatball.scrcpyrelay.stats.MsHistogram()
    private val bufSession = io.github.tunameatball.scrcpyrelay.stats.MsHistogram()

    fun start() {
        Bg.thread("audio-read") { readLoop() }
    }

    fun close() {
        closed = true
        playThread?.interrupt()
    }

    private fun disable(reason: String) {
        if (state == "disabled") return
        state = "disabled"
        AppLog.i("Audio", "disabled reason=$reason")
    }

    private fun readLoop() {
        try {
            val code = source.readCodec()
            val reason = AudioHeader.disabledReason(code)
            if (reason != null) {
                disable(reason)
                if (code != 0 && code != 1) drain() // 모르는 코덱이면 서버는 계속 보낸다
                return
            }
            codecName = AudioHeader.name(code)
            codecCode = code
            val raw = code == AudioHeader.CODEC_RAW
            AppLog.i("Audio", "header codec=$codecName ms=${SystemClock.elapsedRealtime() - t0}")
            // AudioTrack 을 헤더 때 바로 만든다. 첫 소리가 나온 뒤 만들면 그 사이(에뮬레이터 0.6~1초) 쌓인 소리를 시작하자마자 버렸다.
            playThread = Bg.thread("audio-play") { playLoop() }
            while (!closed) {
                val p = source.read()
                val arrivalUs = SystemClock.elapsedRealtimeNanos() / 1000
                if (p !is VideoPacket.Frame) continue
                bytes += p.data.size + 12
                synchronized(lock) { winBytes += p.data.size + 12 }
                if (state != "on") continue
                if (p.config) { startCodec(p.data); continue }
                avSync.onAudioPacket(p.ptsUs, arrivalUs)
                if (lastArrivalUs > 0) {
                    val gap = (arrivalUs - lastArrivalUs) / 1000
                    synchronized(lock) { winGapMax = maxOf(winGapMax, gap) }
                    gaps.add(arrivalUs / 1000, gap.toInt())
                }
                lastArrivalUs = arrivalUs
                if (raw) pushRaw(p) else decodeOrReset(p)
            }
        } catch (t: Throwable) {
            if (closed) return
            if (AudioHeader.isStreamClosed(t)) return // 세션이 닫혔다(영상 쪽이 이유를 남긴다)
            disable("exception:${t.javaClass.simpleName}")
            AppLog.caught("audio_read", t)
            quietly { drain() }
        } finally {
            closed = true
            playThread?.interrupt()
            quietly { codec?.stop() }
            quietly { codec?.release() }
            codec = null
        }
    }

    /** 끈 뒤에도 서버가 보내는 것은 읽어 버린다(서버 쪽 쓰기가 막히지 않게). */
    private fun drain() {
        source.drainForever()
    }

    private var csd: ByteArray? = null
    @Volatile private var decoderResets = 0
    @Volatile private var decoderFlushes = 0

    /**
     * 디코드하다 코덱이 오류 상태가 되면(IllegalStateException·CodecException) 같은 설정으로 다시 만든다(0.6.2).
     * 에뮬레이터 flac udp 에서 c2.android.flac.decoder 가 세션 중 `decodeOneFrame returns error -1007` 로 멈추고, 그 뒤 dequeueInputBuffer 가
     * "Released state" 로 던져 그 세션 내내 소리가 꺼졌다(2번). 닫는 중이면 닫힘으로 보고 조용히 끝낸다.
     */
    private fun decodeOrReset(p: VideoPacket.Frame) {
        try {
            decode(p)
        } catch (e: IllegalStateException) {
            if (closed) throw e // readLoop 가 닫힘으로 보고 줄 없이 끝낸다
            decoderResets++
            val name = codec?.name ?: "-"
            quietly { codec?.release() }
            codec = null
            decIn.clear()
            if (decoderResets > MAX_DECODER_RESETS) { disable("decoder_error"); AppLog.caught("audio_decode", e); return } // 뒤 패킷은 readLoop 가 읽어 버린다
            AppLog.i("Audio", "decoder_reset n=$decoderResets name=$name err=${e.javaClass.simpleName} codec=$codecName")
            csd?.let { startCodec(it) }
        }
    }

    /** 설정 패킷으로 디코더를 만든다: AAC(csd-0 = AudioSpecificConfig), FLAC(csd-0 = fLaC+STREAMINFO), Opus(csd-0 OpusHead·1 지연·2 preroll). */
    private fun startCodec(csd: ByteArray) {
        if (codec != null) return
        this.csd = csd
        val mime = AudioHeader.mime(codecCode) ?: return
        val fmt = MediaFormat.createAudioFormat(mime, SAMPLE_RATE, CHANNELS).apply {
            if (codecCode == AudioHeader.CODEC_AAC) setInteger(MediaFormat.KEY_IS_ADTS, 0)
            setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd))
            if (codecCode == AudioHeader.CODEC_OPUS) {
                fun ns(v: Long) = java.nio.ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(v).apply { flip() }
                setByteBuffer("csd-1", ns(AudioHeader.opusPreSkipNs(csd)))
                setByteBuffer("csd-2", ns(OPUS_SEEK_PREROLL_NS))
            }
        }
        val c = MediaCodec.createDecoderByType(mime)
        c.configure(fmt, null, null, 0)
        c.start()
        codec = c
        AppLog.i("Audio", "decoder name=${c.name} csd_bytes=${csd.size} codec=$codecName")
    }

    private val info = MediaCodec.BufferInfo()
    private var outChannels = CHANNELS
    private var started = false

    private var lastDecPtsUs = Long.MIN_VALUE
    private var frameUs = Long.MAX_VALUE

    private fun decode(p: VideoPacket.Frame) {
        val c = codec ?: return
        // FLAC: 프레임이 빠진 뒤(UDP 잃음) 다음 프레임을 그대로 넣으면 c2.android.flac.decoder 가 `writeCallback: unexpected` 로 멈춘다
        // (에뮬레이터, 손실 뒤에만). 빠진 자리를 보면(pts 가 한 프레임의 1.5배 넘게 뛰면) 넣기 전에 flush 한다(0.6.2).
        if (lastDecPtsUs != Long.MIN_VALUE) {
            val d = p.ptsUs - lastDecPtsUs
            if (d > 0 && d < frameUs) frameUs = d
            if (codecCode == AudioHeader.CODEC_FLAC && frameUs != Long.MAX_VALUE && d > frameUs * 3 / 2) {
                c.flush()
                decIn.clear()
                decoderFlushes++
                eventLine(SystemClock.elapsedRealtime()) { "decoder_flush n=$decoderFlushes gap_ms=${d / 1000} codec=$codecName" }
            }
        }
        lastDecPtsUs = p.ptsUs
        // 입력 칸이 없으면 출력을 빼며 기다린다(최대 200ms). 그래도 없으면 그 패킷을 버리고 센다 — 말없이 버리면 underrun 이 된다.
        val until = SystemClock.elapsedRealtime() + 200
        var idx = c.dequeueInputBuffer(0)
        while (idx < 0) {
            if (!drainOutput(c)) return
            if (SystemClock.elapsedRealtime() > until) { decInDrops++; break }
            idx = c.dequeueInputBuffer(5_000)
        }
        if (idx >= 0) {
            c.getInputBuffer(idx)!!.apply { clear(); put(p.data) }
            decIn[p.ptsUs] = System.nanoTime()
            c.queueInputBuffer(idx, 0, p.data.size, p.ptsUs, 0)
        }
        drainOutput(c)
    }

    @Volatile private var decInDrops = 0

    /** raw: 패킷의 s16le 스테레오를 그대로 버퍼로. 첫 패킷에서 AAC 의 형식 바뀜과 같은 start 줄을 남긴다. */
    private fun pushRaw(p: VideoPacket.Frame) {
        if (!started) onStarted(SAMPLE_RATE, CHANNELS)
        val pcm = ShortArray(p.data.size / 2)
        java.nio.ByteBuffer.wrap(p.data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
        push(pcm, p.ptsUs)
    }

    /** 디코드된(또는 raw) 스테레오 PCM 을 버퍼에 넣는다. */
    private fun push(pcm: ShortArray, ptsUs: Long) {
        val dropped = regulator.push(pcm, ptsUs)
        synchronized(lock) { winInFrames += pcm.size / CHANNELS }
        if (dropped > 0) eventLine(SystemClock.elapsedRealtime()) {
            "drop ms=$dropped reason=burst level_ms=${regulator.levelMs} target_ms=${regulator.targetMs} " +
                "total_ms=${regulator.droppedFrames * 1000 / SAMPLE_RATE}"
        }
    }

    private fun onStarted(sr: Int, ch: Int) {
        started = true
        startedAtMs = SystemClock.elapsedRealtime()
        AppLog.i("Audio", "start codec=$codecName sr=$sr ch=$ch target_ms=${regulator.targetMs} after_ms=${SystemClock.elapsedRealtime() - t0}")
        AppLog.i("Audio", "out " + runCatching { soundInfo(TRACK_GAIN) }.getOrElse { "sound=오류:${it.javaClass.simpleName}" })
    }

    /** 나온 PCM 을 모두 버퍼로 옮긴다. 소리를 끄게 됐으면 false. */
    private fun drainOutput(c: MediaCodec): Boolean {
        while (true) {
            val o = c.dequeueOutputBuffer(info, 0)
            when {
                o >= 0 -> {
                    decIn.remove(info.presentationTimeUs)?.let { t ->
                        val us = (System.nanoTime() - t) / 1000
                        synchronized(lock) { winDecUsSum += us; winDecN++ }
                    }
                    if (decIn.size > 256) decIn.clear() // 짝을 못 찾은 것(디코더가 pts 를 바꿈)이 쌓이지 않게
                    if (info.size > 0) {
                        val b = c.getOutputBuffer(o)!!
                        b.position(info.offset); b.limit(info.offset + info.size)
                        val raw = ShortArray(info.size / 2)
                        b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(raw)
                        val pcm = if (outChannels == 1) ShortArray(raw.size * 2) { raw[it / 2] } else raw
                        push(pcm, info.presentationTimeUs)
                    }
                    c.releaseOutputBuffer(o, false)
                }
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = c.outputFormat
                    val sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    val ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (sr != SAMPLE_RATE || ch !in 1..2) { disable("format_sr${sr}_ch$ch"); return false }
                    outChannels = ch
                    if (!started) onStarted(sr, ch)
                }
                else -> return true
            }
        }
    }

    private fun playLoop() {
        val minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val chunk = ShortArray(CHUNK_FRAMES * CHANNELS)
        val capacity = TrackBuffer.capacityFrames(SAMPLE_RATE, minBuf / (CHANNELS * 2))
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(minBuf, capacity * CHANNELS * 2))
            .build()
        track = t
        val cap = t.bufferCapacityInFrames
        val want = TrackBuffer.initialFrames(t.performanceMode, SAMPLE_RATE, burstFrames, cap)
        val got = if (want < cap) runCatching { t.setBufferSizeInFrames(want) }.getOrDefault(-1) else t.bufferSizeInFrames
        trackBufMs = t.bufferSizeInFrames * 1000 / SAMPLE_RATE
        var holdMinMs = holdMinMs(t)
        AppLog.i("Audio", "track buf_ms=$trackBufMs cap_ms=${cap * 1000 / SAMPLE_RATE} want_frames=$want got_frames=$got burst_frames=${burstFrames ?: "-"} " +
            "min_buf_bytes=$minBuf perf=${t.performanceMode} sr=${t.sampleRate} hold_min_ms=$holdMinMs why=init")
        var trackUnderruns = t.underrunCount
        var lastTick = 0L
        var written = 0L
        var lastAv = 0L
        var lastUnderruns = 0
        val ts = android.media.AudioTimestamp()
        var lastOut = 0L
        var routeLogged = false
        try {
            t.play()
            val playAt = SystemClock.elapsedRealtime()
            while (!closed) {
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - lastOut >= AV_EVERY_MS) {
                    lastOut = nowMs
                    if (!routeLogged && (t.routedDevice != null || nowMs - playAt >= ROUTE_WAIT_MS)) {
                        routeLogged = true
                        AppLog.i("Audio", routeLine(t))
                    }
                    if (regulator.playing) measureOutput(t, ts, written)
                }
                if (nowMs - lastTick >= TICK_MS) {
                    val prevTick = lastTick
                    lastTick = nowMs
                    underrunJudge.poll(nowMs, gaps.lastAt(), { since -> gaps.maxSince(since) })?.let { (at, gap) ->
                        // 도착 빈틈이 목표보다 짧았으면 망 탓이 아니다(출력 쪽): 목표·배운 바닥을 올리지 않는다.
                        val c = if (gap < regulator.targetMs) null else targetCtl.onUnderrun(at, gap)
                        if (gap < regulator.targetMs) eventLine(nowMs) { "target_hold why=output gap_ms=$gap target_ms=${regulator.targetMs}" }
                        if (c != null) onTarget(c)
                        else if (gap > TargetController.CEIL_MS) eventLine(nowMs) {
                            "target_hold why=stall gap_ms=${if (gap == Int.MAX_VALUE) ">${1000}" else gap.toString()} target_ms=${regulator.targetMs}"
                        }
                    }
                    targetCtl.tick(nowMs, gaps.p95(), gaps.maxSince(prevTick))?.let { onTarget(it) }
                    // AudioTrack 자신이 비었으면(재생 스레드가 늦음) 쓰는 크기를 두 배로, 용량까지.
                    val tu = t.underrunCount
                    if (tu > trackUnderruns) {
                        synchronized(lock) { winTrackUnderruns += tu - trackUnderruns }
                        trackUnderruns = tu
                        TrackBuffer.onUnderrun(t.bufferSizeInFrames, t.bufferCapacityInFrames)?.let { next ->
                            val before = trackBufMs
                            quietly { t.setBufferSizeInFrames(next) }
                            trackBufMs = t.bufferSizeInFrames * 1000 / SAMPLE_RATE
                            holdMinMs = holdMinMs(t)
                            judge.shiftBase(trackBufMs - before)
                            AppLog.i("Audio", "track buf_ms=$trackBufMs from_ms=$before track_underrun_n=$tu hold_min_ms=$holdMinMs why=underrun")
                        }
                    }
                }
                // 조절기가 비어 가도 AudioTrack 에 아직 소리가 있으면 기다린다(0.6.0). BT 출력은 몰아서 가져가 조절기만 먼저 비는데,
                // 그때 조용함을 넣고 목표까지 다시 채우면 들리는 끊김이 되고 바닥도 잘못 오른다(실기기 raw: 빈틈 ≤59ms < 목표 100ms 에서 1분 꼴).
                // 문턱은 쓰는 크기·burst 에서 낸다(0.6.2, TrackBuffer.holdMinFrames).
                if (regulator.shortFor(CHUNK_FRAMES)) {
                    val qMs = OutputLatency.ms(written - (t.playbackHeadPosition.toLong() and 0xffffffffL), SAMPLE_RATE)
                    if (qMs > holdMinMs) {
                        synchronized(lock) { winHoldMs += HOLD_SLEEP_MS }
                        Thread.sleep(HOLD_SLEEP_MS)
                        continue
                    }
                    lastShortTrackMs = qMs
                }
                regulator.pull(chunk, nowMs)
                if (regulator.playing) {
                    var sq = 0.0
                    for (s in chunk) sq += s.toDouble() * s
                    synchronized(lock) { winRmsSum += kotlin.math.sqrt(sq / chunk.size); winRmsN++ }
                }
                val u = regulator.underruns
                if (u != lastUnderruns) {
                    synchronized(lock) { winUnderruns += u - lastUnderruns }
                    lastUnderruns = u
                    // src=reg: 조절기가 비었고 AudioTrack 에도 hold 문턱 이하만 남았다(곧 들리는 끊김). AudioTrack 자신의 underrun 은 track_underrun_n.
                    eventLine(nowMs) { "underrun n=$u target_ms=${regulator.targetMs} src=reg track_q_ms=$lastShortTrackMs track_underrun_n=${t.underrunCount}" }
                    underrunJudge.onUnderrun(nowMs)
                }
                // 앱 소리 크기(1.0.8): 세기(rms)는 원래 소리로 잰 뒤에 곱한다. 100% 면 아무것도 하지 않는다.
                gainRamp.apply(chunk, CHANNELS, AppGain.gainFor(AppGain.current))
                val w = t.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                if (w < 0) { disable("track_write_$w"); break }
                written += w / CHANNELS
                synchronized(lock) { winOutFrames += w / CHANNELS }
                if (nowMs - lastAv >= AV_EVERY_MS && regulator.playing) {
                    lastAv = nowMs
                    val pending = written - (t.playbackHeadPosition.toLong() and 0xffffffffL)
                    val playingPts = regulator.headPtsUs - pending * 1_000_000L / SAMPLE_RATE
                    val nowUs = SystemClock.elapsedRealtimeNanos() / 1000
                    val diff = avSync.diffMs(playingPts, nowUs)
                    if (diff != null && startedAtMs > 0) {
                        synchronized(lock) { avSamples += diff; winAvSum += diff; winAvN++ }
                        val healthy = avSync.videoHealthy(nowUs)
                        if (!healthy) synchronized(lock) { winVideoHold++ }
                        val fix = judge.onSample(diff, nowMs, nowMs - startedAtMs, healthy)
                        if (fix != null) {
                            val (action, done) = when (fix) {
                                is AvJudge.Fix.Drop -> "drop" to regulator.dropForSync(fix.ms)
                                is AvJudge.Fix.Insert -> "insert" to regulator.insertForSync(fix.ms)
                            }
                            synchronized(lock) { avFixes++ }
                            AppLog.i("Audio", "av_correct diff_ms=$diff base_ms=${judge.baseMs} excess_ms=${judge.lastExcessMs} action=$action " +
                                "want_ms=${when (fix) { is AvJudge.Fix.Drop -> fix.ms; is AvJudge.Fix.Insert -> fix.ms }} ms=$done next_interval_ms=${judge.intervalMs}")
                        }
                    }
                }
            }
        } finally {
            quietly { t.pause(); t.flush() }
            quietly { t.release() }
            track = null
        }
    }

    private fun holdMinMs(t: AudioTrack): Int =
        TrackBuffer.holdMinFrames(t.bufferSizeInFrames, burstFrames, CHUNK_FRAMES, SAMPLE_RATE) * 1000 / SAMPLE_RATE

    /** 세션 시작 한 줄: 실제 출력 장치, 장치·폰 기본·트랙 샘플레이트, 요청·실제 performance mode. */
    private fun routeLine(t: AudioTrack): String {
        val d = t.routedDevice
        val rates = d?.sampleRates?.let { if (it.isEmpty()) "any" else it.joinToString("/") } ?: "-"
        return "route dev=${d?.let { io.github.tunameatball.scrcpyrelay.log.SoundState.kind(it.type) } ?: "-"} dev_sr=$rates out_sr=${outSampleRate ?: "-"} " +
            "track_sr=${t.sampleRate} perf=${OutputLatency.perfName(t.performanceMode)} perf_req=${OutputLatency.perfName(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)} " +
            "burst_frames=${burstFrames ?: "-"} buf_ms=$trackBufMs"
    }

    /** 재생 스레드에서 100ms 마다: 트랙 줄(써 넣음 − 헤드)과 실제 출력 대기(써 넣음 − 타임스탬프 재생 위치), 지터 버퍼. */
    private fun measureOutput(t: AudioTrack, ts: android.media.AudioTimestamp, written: Long) {
        val q = OutputLatency.ms(written - (t.playbackHeadPosition.toLong() and 0xffffffffL), SAMPLE_RATE)
        val lat = if (t.getTimestamp(ts)) OutputLatency.playMs(written, ts.framePosition, ts.nanoTime, System.nanoTime(), SAMPLE_RATE) else null
        val buf = regulator.levelMs
        synchronized(lock) {
            winTrackQSum += q; winTrackQN++
            if (lat != null) { winPlayLatSum += lat; winPlayLatN++; if (lat > winPlayLatMax) winPlayLatMax = lat }
        }
        if (lat != null) playLatSession.add(lat.toLong())
        bufSession.add(buf.toLong())
    }

    @Volatile private var trackBufMs = 0
    @Volatile private var targetChanges = 0

    /** 목표 버퍼가 바뀌었다: 버퍼와 av 기준을 같이 옮기고 한 줄. */
    private fun onTarget(c: TargetController.Change) {
        regulator.targetMs = c.toMs
        judge.shiftBase(c.toMs - c.fromMs)
        targetChanges++
        AppLog.i("Audio", "target ms=${c.toMs} from_ms=${c.fromMs} why=${c.why} gap_p95_ms=${gaps.p95() ?: "-"} base_ms=${judge.baseMs ?: "-"} " +
            "learned_floor_ms=${targetCtl.learnedFloorMs}")
    }

    /** Stats 줄 뒷부분(5초 창). 창 셈을 비운다. */
    fun windowStats(secs: Double): String {
        synchronized(lock) {
            val dropMs = (regulator.droppedFrames - winDropFrames) * 1000 / SAMPLE_RATE
            winDropFrames = regulator.droppedFrames
            val av = if (winAvN > 0) (winAvSum / winAvN).toString() else "-"
            val rms = if (winRmsN > 0) "%.1f".format(20 * kotlin.math.log10((winRmsSum / winRmsN).coerceAtLeast(1.0) / 32768.0)) else "-"
            val s = "audio=$state aud_buf_ms=${regulator.averageMs ?: regulator.levelMs} aud_drop_ms=$dropMs aud_underrun_n=$winUnderruns " +
                "av_diff_ms=$av aud_kbps=${"%.0f".format(winBytes * 8 / secs / 1000)} aud_rms_dbfs=$rms " +
                "aud_dec_in_drop_n=$decInDrops aud_in_ms=${winInFrames * 1000 / SAMPLE_RATE} aud_out_ms=${winOutFrames * 1000 / SAMPLE_RATE} aud_gap_max_ms=$winGapMax " +
                "av_parts_ms=${avSync.lastParts?.let { "${it.first}/${it.second}" } ?: "-"} " +
                "av_base_ms=${judge.baseMs ?: "-"} av_fix_n=$avFixes av_video_hold_n=$winVideoHold " +
                "aud_target_ms=${regulator.targetMs} aud_track_ms=$trackBufMs aud_gap_p95_ms=${gaps.p95() ?: "-"} " +
                "aud_trk_q_ms=${if (winTrackQN > 0) winTrackQSum / winTrackQN else "-"} " +
                "aud_play_lat_ms=${if (winPlayLatN > 0) winPlayLatSum / winPlayLatN else "-"} aud_play_lat_max_ms=${if (winPlayLatN > 0) winPlayLatMax else "-"} " +
                "aud_dec_us_avg=${if (winDecN > 0) winDecUsSum / winDecN else if (codecCode == AudioHeader.CODEC_RAW) 0 else "-"} " +
                "aud_hold_ms=$winHoldMs aud_track_underrun_n=$winTrackUnderruns aud_gain=${"%.3f".format(java.util.Locale.ROOT, AppGain.gainFor(AppGain.current))}"
            winDecUsSum = 0; winDecN = 0; winHoldMs = 0; winTrackUnderruns = 0
            winTrackQSum = 0; winTrackQN = 0; winPlayLatSum = 0; winPlayLatN = 0; winPlayLatMax = 0
            winInFrames = 0; winOutFrames = 0; winGapMax = 0; winVideoHold = 0
            winBytes = 0; winUnderruns = 0; winAvSum = 0; winAvN = 0; winRmsSum = 0.0; winRmsN = 0
            return s
        }
    }

    /** Session summary 뒷부분. */
    fun summary(): String {
        val p95 = synchronized(lock) {
            io.github.tunameatball.scrcpyrelay.stats.Quantile.ofInts(avSamples, 95)?.toString() ?: "-"
        }
        val drift = regulator.driftFrames * 1000 / SAMPLE_RATE
        return "audio=$state aud_drop_ms=${regulator.droppedFrames * 1000 / SAMPLE_RATE} aud_underrun_n=${regulator.underruns} " +
            "av_diff_p95_ms=$p95 av_base_ms=${judge.baseMs ?: "-"} av_fix_n=$avFixes aud_target_ms=${regulator.targetMs} " +
            "aud_target_changes=$targetChanges aud_track_ms=$trackBufMs aud_drift_ms=$drift aud_insert_ms=${regulator.insertedFrames * 1000 / SAMPLE_RATE} aud_bytes=$bytes " +
            "aud_buf_p50_ms=${bufSession.summary()?.first ?: "-"} aud_play_lat_p50_ms=${playLatSession.summary()?.first ?: "-"} " +
            "aud_play_lat_p95_ms=${playLatSession.summary()?.second ?: "-"} aud_codec=$codecName"
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2
        /** 재생 쪽이 한 번에 꺼내는 양(5ms). */
        const val CHUNK_FRAMES = 240
        /** 앱 소리 크기를 바꿀 때 고르게 옮기는 시간(딸깍 없게, 귀에는 바로). */
        const val GAIN_RAMP_MS = 20
        /** AudioTrack 소리 크기. 바꾸지 않는다(1.0). */
        const val TRACK_GAIN = 1.0f
        const val AV_EVERY_MS = 100L
        /** 목표·트랙 버퍼 점검 간격. */
        const val TICK_MS = 250L
        /** 출력 장치가 정해지기를 기다리는 최대 시간(그 뒤엔 dev=- 로 남긴다). */
        const val ROUTE_WAIT_MS = 2_000L
        /** Opus csd-2(seek preroll, 80ms, MediaCodec 문서의 권장값). */
        const val OPUS_SEEK_PREROLL_NS = 80_000_000L
        /** 한 세션에서 디코더를 다시 만드는 최대 횟수. 넘으면 소리를 끈다(decoder_error). */
        const val MAX_DECODER_RESETS = 5
        /** hold 중 한 번 기다리는 시간. 문턱은 [TrackBuffer.holdMinFrames]. */
        const val HOLD_SLEEP_MS = 2L

        /** 기기의 FLAC·Opus 디코더 이름(처음 한 번 `Audio codecs` 줄, 기기에 c2.android.opus.decoder 가 있는지). 없으면 "없음". */
        fun decoderNames(): String = listOf(android.media.MediaFormat.MIMETYPE_AUDIO_FLAC to "flac", android.media.MediaFormat.MIMETYPE_AUDIO_OPUS to "opus")
            .joinToString(" ") { (mime, n) ->
                val names = runCatching {
                    android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                        .filter { !it.isEncoder && mime in it.supportedTypes }.map { it.name }
                }.getOrDefault(emptyList())
                "$n=${names.joinToString(",").ifEmpty { "없음" }}"
            }

        /** 켬 세션 Stats 의 소리 칸 이름(windowStats 와 같은 차례). 끔 세션은 같은 칸을 `-` 로 채운다. */
        val STATS_FIELDS = listOf("aud_buf_ms", "aud_drop_ms", "aud_underrun_n", "av_diff_ms", "aud_kbps", "aud_rms_dbfs",
            "aud_dec_in_drop_n", "aud_in_ms", "aud_out_ms", "aud_gap_max_ms", "av_parts_ms", "av_base_ms", "av_fix_n", "av_video_hold_n",
            "aud_target_ms", "aud_track_ms", "aud_gap_p95_ms", "aud_trk_q_ms", "aud_play_lat_ms", "aud_play_lat_max_ms", "aud_dec_us_avg", "aud_hold_ms", "aud_track_underrun_n",
            "aud_gain")
        /** 켬 세션 summary 의 소리 칸 이름(summary 와 같은 차례). */
        val SUMMARY_FIELDS = listOf("aud_drop_ms", "aud_underrun_n", "av_diff_p95_ms", "av_base_ms", "av_fix_n", "aud_target_ms",
            "aud_target_changes", "aud_track_ms", "aud_drift_ms", "aud_insert_ms", "aud_bytes", "aud_buf_p50_ms", "aud_play_lat_p50_ms",
            "aud_play_lat_p95_ms", "aud_codec")

        /** 소리를 끈 세션의 Stats·summary 꼴(켬과 같은 칸, 값은 `-`). */
        val OFF_STATS = "audio=off " + STATS_FIELDS.joinToString(" ") { "$it=-" }
        val OFF_SUMMARY = "audio=off " + SUMMARY_FIELDS.joinToString(" ") { "$it=-" }
    }
}
