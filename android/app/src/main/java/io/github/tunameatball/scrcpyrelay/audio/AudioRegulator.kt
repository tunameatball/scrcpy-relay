package io.github.tunameatball.scrcpyrelay.audio

/**
 * 소리 버퍼 다스리기(0.1.22, scrcpy 클라이언트 audio regulator 를 본뜸). 받은 PCM 을 쌓고, 재생 쪽이 일정한 크기로 꺼내 간다.
 * 안드로이드 API 를 쓰지 않아 JVM 시험에서 돈다. 모든 메서드는 동기화된다(디코더 스레드가 넣고 재생 스레드가 꺼낸다).
 *
 * - 처음과 빈 뒤에는 목표([targetMs], Wi-Fi 60·셀룰러 100ms)만큼 찰 때까지 조용함을 낸다.
 * - 목표+150ms 를 넘게 몰려 오면 오래된 것을 목표까지 버린다(이어지는 소리는 짧게 키운다).
 * - 비면 있는 만큼 줄여 내고 나머지는 조용함, underrun 하나를 센다.
 * - 1초 이동 평균이 목표와 ±20ms 이상 벌어지면 0.5% 이하로 덜 내거나(버림) 더 낸다(끼움).
 * - 소리·영상 차이 고치기는 [AvJudge] 가 언제·얼마나를 정하고 [dropForSync]·[insertForSync] 로 한다.
 */
class AudioRegulator(
    targetMs: Int,
    val sampleRate: Int = 48_000,
    val channels: Int = 2,
    capacityMs: Int = 2_000,
) {
    @Volatile var targetMs: Int = targetMs

    private val capacity = sampleRate * capacityMs / 1000
    private val buf = ShortArray(capacity * channels)
    private var head = 0 // 프레임 자리
    private var size = 0 // 프레임 수

    /** 재생 중인지(아니면 목표까지 채우는 중). */
    var playing = false
        @Synchronized get
        private set

    /** 버퍼 맨 앞 프레임의 pts(µs). 버퍼가 빈 적이 없으면 -1. 다음에 재생 쪽으로 나갈 소리의 시각이다. */
    var headPtsUs = -1L
        @Synchronized get
        private set

    // 누적 셈(세션 전체)
    var droppedFrames: Long = 0L
        @Synchronized get
        private set
    var underruns: Int = 0
        @Synchronized get
        private set
    var driftFrames: Long = 0L
        @Synchronized get
        private set
    var insertedFrames: Long = 0L
        @Synchronized get
        private set

    private var fadeIn = 0
    private val avgT = ArrayDeque<Long>()
    private val avgL = ArrayDeque<Int>()
    private var avgSum = 0L

    val levelMs: Int @Synchronized get() = (size * 1000L / sampleRate).toInt()

    /** 1초 이동 평균(ms). 창이 아직 0.9초가 안 차면 null. */
    val averageMs: Int?
        @Synchronized get() {
            if (avgT.isEmpty() || avgT.last() - avgT.first() < AVG_WINDOW_MS * 9 / 10) return null
            return (avgSum / avgL.size * 1000 / sampleRate).toInt()
        }

    private fun frames(ms: Int) = (sampleRate.toLong() * ms / 1000).toInt()
    private fun us(frames: Int) = frames * 1_000_000L / sampleRate

    /**
     * 디코딩한 PCM(채널 섞어 늘어놓은 16비트)을 넣는다. [ptsUs] 는 첫 프레임의 시각.
     * 몰려 와서 버렸으면 버린 ms, 아니면 0.
     */
    @Synchronized
    fun push(pcm: ShortArray, ptsUs: Long): Int {
        val n = pcm.size / channels
        var dropped = 0
        if (n > capacity - size) dropped += dropOldest(n - (capacity - size))
        val toCopy = minOf(n, capacity)
        val skip = n - toCopy
        if (size == 0) headPtsUs = ptsUs + us(skip)
        var w = (head + size) % capacity
        for (f in skip until n) {
            System.arraycopy(pcm, f * channels, buf, w * channels, channels)
            w = (w + 1) % capacity
        }
        size += toCopy
        val over = targetMs + DROP_OVER_MS
        if (levelMs > over) dropped += dropOldest(size - frames(targetMs))
        if (dropped > 0) fadeIn = FADE_FRAMES
        return (dropped * 1000L / sampleRate).toInt()
    }

    private fun dropOldest(n: Int): Int {
        val k = n.coerceIn(0, size)
        head = (head + k) % capacity
        size -= k
        headPtsUs += us(k)
        droppedFrames += k
        return k
    }

    /** 재생 중인데 다음 [n] 프레임을 다 줄 수 없다(이대로 pull 하면 underrun). */
    @Synchronized
    fun shortFor(n: Int): Boolean = playing && size < n + maxOf(1, (n * DRIFT_MAX).toInt())

    /** [out] 을 가득 채운다(재생 스레드가 부른다). [nowMs] 는 이동 평균의 시계. */
    @Synchronized
    fun pull(out: ShortArray, nowMs: Long) {
        val n = out.size / channels
        if (!playing) {
            if (size >= frames(targetMs)) {
                playing = true
                fadeIn = FADE_FRAMES
                clearAverage()
            } else {
                out.fill(0)
                return
            }
        }
        recordLevel(nowMs)
        var consume = n
        val avg = averageMs
        if (avg != null) {
            val step = maxOf(1, (n * DRIFT_MAX).toInt())
            if (avg - targetMs >= DRIFT_MS) consume = n + step
            else if (avg - targetMs <= -DRIFT_MS) consume = n - step
        }
        if (size < consume) {
            // 비었다: 있는 만큼 줄여 내고 조용함.
            val k = size
            for (f in 0 until k) copyFrame((head + f) % capacity, out, f)
            for (f in 0 until minOf(FADE_FRAMES, k)) scaleFrame(out, k - 1 - f, f.toFloat() / FADE_FRAMES)
            java.util.Arrays.fill(out, k * channels, out.size, 0)
            head = (head + k) % capacity
            headPtsUs += us(k)
            size = 0
            underruns++
            playing = false
            clearAverage()
            return
        }
        if (consume == n) {
            for (f in 0 until n) copyFrame((head + f) % capacity, out, f)
        } else {
            // 선형 보간으로 consume 프레임을 n 프레임에 맞춘다(0.5% 이하라 들리지 않는다).
            for (f in 0 until n) {
                val pos = f.toDouble() * (consume - 1) / (n - 1).coerceAtLeast(1)
                val i0 = pos.toInt()
                val i1 = minOf(i0 + 1, consume - 1)
                val t = pos - i0
                val a = ((head + i0) % capacity) * channels
                val b = ((head + i1) % capacity) * channels
                for (c in 0 until channels) out[f * channels + c] = (buf[a + c] * (1 - t) + buf[b + c] * t).toInt().toShort()
            }
            driftFrames += consume - n
        }
        head = (head + consume) % capacity
        size -= consume
        headPtsUs += us(consume)
        if (fadeIn > 0) {
            val k = minOf(fadeIn, n)
            val done = FADE_FRAMES - fadeIn
            for (f in 0 until k) scaleFrame(out, f, (done + f).toFloat() / FADE_FRAMES)
            fadeIn -= k
        }
    }

    /**
     * 소리가 늦다: 목표보다 더 쌓인 몫 안에서 [ms] 만큼 버린다. 쌓인 몫은 1초 평균으로 본다 — 순간 수위는 흔들림 버퍼(막 몰려 온 것)라
     * 그걸 버리면 곧 비어 underrun 이 된다. 버릴 몫이 20ms 도 안 되면 그대로 둔다. 버린 ms.
     */
    @Synchronized
    fun dropForSync(ms: Int): Int {
        val avgFrames = averageMs?.let { frames(it) } ?: size
        val want = minOf(frames(ms), avgFrames - frames(targetMs), size - frames(targetMs))
        if (want < frames(AV_MIN_FIX_MS)) return 0
        val k = dropOldest(want)
        if (k > 0) fadeIn = FADE_FRAMES
        return (k * 1000L / sampleRate).toInt()
    }

    /** 소리가 이르다(영상이 늦다): 소리 앞에 조용함을 끼운다(최대 500ms). 끼운 ms. */
    @Synchronized
    fun insertForSync(ms: Int): Int {
        val k = minOf(frames(ms), frames(AV_MAX_INSERT_MS), capacity - size)
        if (k <= 0) return 0
        head = ((head - k) % capacity + capacity) % capacity
        for (f in 0 until k) java.util.Arrays.fill(buf, ((head + f) % capacity) * channels, ((head + f) % capacity) * channels + channels, 0)
        size += k
        headPtsUs -= us(k)
        insertedFrames += k
        return (k * 1000L / sampleRate).toInt()
    }

    private fun recordLevel(nowMs: Long) {
        avgT.addLast(nowMs); avgL.addLast(size); avgSum += size
        while (avgT.isNotEmpty() && nowMs - avgT.first() > AVG_WINDOW_MS) { avgT.removeFirst(); avgSum -= avgL.removeFirst() }
    }

    private fun clearAverage() { avgT.clear(); avgL.clear(); avgSum = 0 }

    private fun copyFrame(from: Int, out: ShortArray, to: Int) = System.arraycopy(buf, from * channels, out, to * channels, channels)

    private fun scaleFrame(out: ShortArray, f: Int, g: Float) {
        for (c in 0 until channels) out[f * channels + c] = (out[f * channels + c] * g).toInt().toShort()
    }

    companion object {
        const val DROP_OVER_MS = 150
        const val DRIFT_MS = 20
        const val DRIFT_MAX = 0.005
        const val AV_MAX_INSERT_MS = 500
        const val AV_MIN_FIX_MS = 20
        const val AVG_WINDOW_MS = 1_000L
        /** 2ms 에 걸쳐 키우고 줄인다(딸깍 소리 막기). */
        const val FADE_FRAMES = 96
    }
}

/**
 * 소리·영상 차이(av_diff) 재기. 두 흐름의 pts 가 같은 시계라는 보장이 없어서, 흐름마다 "도착 시각 − pts" 의 최솟값(가장 빨리 온
 * 패킷)을 그 흐름의 기준으로 삼는다. 그러면 각 흐름의 늦음 = 실제 시각 − (pts + 기준) 이고, av_diff = 소리 늦음 − 영상 늦음.
 * 서버 안의 캡처 차이는 못 보지만, 앱 쪽 버퍼·디코더·재생이 만든 차이는 본다. 최솟값은 10초 창으로 굴린다(시계가 조금씩 흘러도).
 */
class AvSync(private val windowUs: Long = 10_000_000L) {
    private val audio = io.github.tunameatball.scrcpyrelay.stats.SlidingMin(windowUs)
    private val video = io.github.tunameatball.scrcpyrelay.stats.SlidingMin(windowUs)
    private var videoLateUs: Long? = null
    /** 마지막 [diffMs] 의 두 몫(소리 늦음, 영상 늦음 ms). 로그 진단용. */
    @Volatile var lastParts: Pair<Int, Int>? = null; private set

    @Synchronized fun onAudioPacket(ptsUs: Long, arrivalUs: Long) = audio.add(arrivalUs - ptsUs, arrivalUs)
    @Synchronized fun onVideoPacket(ptsUs: Long, arrivalUs: Long) = video.add(arrivalUs - ptsUs, arrivalUs)

    private var lastDrawnUs = 0L
    private var lastGapEndUs = Long.MIN_VALUE / 2

    private val lateT = ArrayDeque<Long>()
    private val lateV = ArrayDeque<Long>()

    /** 영상 프레임 하나를 화면에 냈다. */
    @Synchronized fun onVideoDrawn(ptsUs: Long, drawnUs: Long) {
        if (lastDrawnUs > 0 && drawnUs - lastDrawnUs >= VIDEO_GAP_US) lastGapEndUs = drawnUs
        lastDrawnUs = drawnUs
        val off = video.get() ?: return
        val late = drawnUs - (ptsUs + off)
        videoLateUs = late
        lateT.addLast(drawnUs); lateV.addLast(late)
        while (lateT.isNotEmpty() && drawnUs - lateT.first() > VIDEO_SETTLE_US) { lateT.removeFirst(); lateV.removeFirst() }
    }

    /**
     * 영상이 멀쩡한지: 200ms 안에 그린 프레임이 있고, 200ms 넘는 빈틈이 끝난 지 1초가 지났다. 영상이 멈춘 동안의 av_diff 는
     * 영상 탓이라 소리를 고치지 않는다(netem: 멈춘 영상에 맞춰 조용함 500ms 를 끼웠다가, 영상이 따라잡자 다시 버렸다).
     */
    @Synchronized fun videoHealthy(nowUs: Long): Boolean =
        lastDrawnUs > 0 && nowUs - lastDrawnUs < VIDEO_GAP_US && nowUs - lastGapEndUs >= VIDEO_SETTLE_US && videoLateSteady()

    /**
     * 지난 1초 영상 늦음이 100ms 안에서 고른지. 멈춤 뒤 디코더가 밀린 프레임을 몰아 그리는 동안은 프레임은 고르게 나와도 늦음이 줄어 가는 중이라
     * 그때의 av_diff 로 조용함을 끼우면 안 된다(netem 5초: 멈춤 5.7초 뒤 74fps 로 따라잡는 동안 av_diff −516).
     */
    private fun videoLateSteady(): Boolean {
        if (lateV.isEmpty()) return true
        var lo = Long.MAX_VALUE; var hi = Long.MIN_VALUE
        for (v in lateV) { if (v < lo) lo = v; if (v > hi) hi = v }
        return hi - lo <= VIDEO_LATE_SPREAD_US
    }

    companion object {
        const val VIDEO_GAP_US = 200_000L
        const val VIDEO_SETTLE_US = 1_000_000L
        const val VIDEO_LATE_SPREAD_US = 100_000L
    }

    /** 지금 들리는 소리의 pts 로 av_diff(ms, +면 소리가 늦다). 아직 모르면 null. */
    @Synchronized fun diffMs(audioPlayingPtsUs: Long, nowUs: Long): Int? {
        val off = audio.get() ?: return null
        val v = videoLateUs ?: return null
        val a = nowUs - (audioPlayingPtsUs + off)
        lastParts = (a / 1000).toInt() to (v / 1000).toInt()
        return ((a - v) / 1000).toInt()
    }
}

/**
 * 소리·영상 차이를 언제 얼마나 고칠지(0.1.22 이후). av_diff 에는 늘 있는 몫(재생 장치 지연 + 목표 버퍼, 에뮬레이터 ~196ms)이 들어 있어
 * 그대로 ±200ms 로 보면 평소 흔들림이 문턱을 넘나들어 쓸모없이 버렸다(10분 시험 29번, 한 번에 31~112ms). 그래서
 * - 기준(av_base): 소리 시작 3~13초의 중앙값. 기준이 서기 전엔 고치지 않는다.
 * - 넘침 = av_diff − 기준. |넘침| ≥ 200ms 가 3초 이어지면 고친다: +면 버림, −면 조용함 끼움(≤500ms).
 * - 영상이 멈췄거나 막 풀렸으면(AvSync.videoHealthy) 보지 않는다.
 * - 고친 3초 뒤에도 넘침이 200ms 안으로 안 들어왔으면 다음 고침 간격을 두 배(3→6→12→24→30초), 들어왔으면 3초로 되돌린다.
 */
class AvJudge(
    private val settleFromMs: Long = 3_000,
    private val settleToMs: Long = 13_000,
) {
    sealed class Fix { data class Drop(val ms: Int) : Fix(); data class Insert(val ms: Int) : Fix() }

    var baseMs: Int? = null; private set
    var intervalMs: Long = MIN_INTERVAL_MS; private set
    var lastExcessMs: Int? = null; private set
    private val settle = ArrayList<Int>()
    private var holdSince = -1L
    private var lastFixAt = Long.MIN_VALUE / 2
    private var verified = true

    /**
     * 소리 쪽 늘 있는 지연이 [deltaMs] 만큼 바뀌었다(목표 버퍼·AudioTrack 버퍼). 기준을 같이 옮긴다 — 안 그러면 목표를 바꾼 것이 넘침으로 보여
     * 고침이 돈다. 기준이 서기 전이면 모아 둔 표본을 옮긴다.
     */
    fun shiftBase(deltaMs: Int) {
        val b = baseMs
        if (b != null) baseMs = b + deltaMs
        else for (i in settle.indices) settle[i] = settle[i] + deltaMs
    }

    /** av_diff 표본 하나. [sinceStartMs] 는 소리 시작부터. 고칠 때만 Fix. */
    fun onSample(diffMs: Int, nowMs: Long, sinceStartMs: Long, videoHealthy: Boolean): Fix? {
        val base = baseMs
        if (base == null) {
            if (sinceStartMs in settleFromMs until settleToMs && videoHealthy) settle += diffMs
            if (sinceStartMs >= settleToMs && settle.size >= MIN_SETTLE_SAMPLES) baseMs = settle.sorted()[settle.size / 2]
            return null
        }
        val excess = diffMs - base
        lastExcessMs = excess
        if (!videoHealthy) { holdSince = -1; return null }
        if (!verified && nowMs - lastFixAt >= CHECK_AFTER_MS) {
            verified = true
            intervalMs = if (kotlin.math.abs(excess) < LIMIT_MS) MIN_INTERVAL_MS else minOf(intervalMs * 2, MAX_INTERVAL_MS)
        }
        if (kotlin.math.abs(excess) < LIMIT_MS) {
            holdSince = -1
            if (verified) intervalMs = MIN_INTERVAL_MS // 돌아왔다: 다음엔 다시 3초부터
            return null
        }
        if (holdSince < 0) holdSince = nowMs
        if (nowMs - holdSince < HOLD_MS || nowMs - lastFixAt < intervalMs) return null
        holdSince = -1
        lastFixAt = nowMs
        verified = false
        return if (excess > 0) Fix.Drop(excess) else Fix.Insert(minOf(-excess, AudioRegulator.AV_MAX_INSERT_MS))
    }

    companion object {
        const val LIMIT_MS = 200
        const val HOLD_MS = 3_000L
        const val CHECK_AFTER_MS = 3_000L
        const val MIN_INTERVAL_MS = 3_000L
        const val MAX_INTERVAL_MS = 30_000L
        const val MIN_SETTLE_SAMPLES = 20
    }
}

/** 소리 소켓 첫 4바이트(코덱 id 또는 끔 표시, scrcpy Streamer.writeAudioHeader/writeDisableStream). */
object AudioHeader {
    const val CODEC_AAC = 0x00616163
    /** scrcpy raw(0.5.1): 48kHz 스테레오 s16le, 패킷마다 12바이트 머리 + PCM. 설정(config) 패킷이 없다. */
    const val CODEC_RAW = 0x00726177
    /** 중계기가 raw 를 바꿔 보내는 것(0.6.0): FLAC(첫 설정 패킷 = fLaC+STREAMINFO), Opus(첫 설정 패킷 = OpusHead). */
    const val CODEC_FLAC = 0x666c6163
    const val CODEC_OPUS = 0x6f707573

    /** 로그의 codec= 값. */
    fun name(code: Int): String = when (code) {
        CODEC_AAC -> "aac"; CODEC_RAW -> "raw"; CODEC_FLAC -> "flac"; CODEC_OPUS -> "opus"; else -> "%08x".format(code)
    }

    /** MediaCodec mime(raw 는 디코더가 없다). */
    fun mime(code: Int): String? = when (code) {
        CODEC_AAC -> android.media.MediaFormat.MIMETYPE_AUDIO_AAC
        CODEC_FLAC -> android.media.MediaFormat.MIMETYPE_AUDIO_FLAC
        CODEC_OPUS -> android.media.MediaFormat.MIMETYPE_AUDIO_OPUS
        else -> null
    }

    /** OpusHead 의 pre-skip(샘플, 10~11번 바이트 LE) → MediaCodec csd-1 의 코덱 지연(ns). 짧으면 0. */
    fun opusPreSkipNs(head: ByteArray): Long =
        if (head.size >= 12) (((head[10].toInt() and 0xff) or ((head[11].toInt() and 0xff) shl 8)).toLong() * 1_000_000_000L / 48_000) else 0

    /**
     * 소리 읽기가 받은 예외가 '세션이 닫힘' 인지. IOException(소켓 끝) 과, dadb 가 닫힌 스트림을 읽을 때 던지는
     * IllegalStateException("Not listening for localId …") 은 닫힘이다 — 고장(`Audio disabled`)으로 남기지 않는다.
     * 에뮬레이터 capture_reset 에서 세션이 먼저 닫혀 `Audio disabled reason=exception:IllegalStateException` 이 남았다.
     */
    fun isStreamClosed(t: Throwable): Boolean =
        t is java.io.IOException || (t is IllegalStateException && t.message?.startsWith("Not listening") == true)

    /** null 이면 그 코덱(AAC·raw)으로 시작한다. 아니면 끈 까닭. */
    fun disabledReason(code: Int): String? = when (code) {
        CODEC_AAC, CODEC_RAW, CODEC_FLAC, CODEC_OPUS -> null
        0 -> "server_disabled"
        1 -> "server_error"
        else -> "codec_%08x".format(code)
    }
}
