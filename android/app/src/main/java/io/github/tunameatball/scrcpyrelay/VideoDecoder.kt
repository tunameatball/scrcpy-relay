package io.github.tunameatball.scrcpyrelay

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec
import io.github.tunameatball.scrcpyrelay.scrcpy.VideoPacket
import java.nio.ByteBuffer

/**
 * H.264 → Surface. 저지연 설정은 [LatencyOpts]: 최신 프레임만 표시, SPS 패치, 퀄컴 operating-rate, configure 사다리.
 * 세션 메타(크기)가 바뀌면 디코더를 버리고, SPS 가 든 다음 패킷에서 다시 만든다.
 */
class VideoDecoder(
    private val surface: Surface,
    /** 출력 하나가 나올 때마다(pts µs, 시각 ns — elapsedRealtimeNanos). 진단용. */
    private val onOutput: (ptsUs: Long, atNs: Long) -> Unit = { _, _ -> },
    /** 화면 프레임 사이가 [RENDER_GAP_STALL_MS] 이상 비었을 때(간격 ms). 디코더 출력 스레드에서 불린다. */
    private val onRenderGap: (gapMs: Long) -> Unit = {},
    /** 디코더 입력 시각과 실제 표시 시각(setOnFrameRenderedListener)을 받는다. */
    private val meter: io.github.tunameatball.scrcpyrelay.stats.StreamMeter? = null,
    private val opts: LatencyOpts = LatencyOpts(),
    /** 최신 프레임만 표시할 때 앞에서 버린(render=false) 프레임의 pts. 디코더 출력 스레드에서 불린다. */
    private val onSkipped: (ptsUs: Long) -> Unit = {},
    /** 시험용: 하드웨어 start 직전에 던져 NO_MEMORY 를 흉내 낸다. 릴리스는 늘 아무것도 하지 않는다. */
    private val fault: DecoderFault = DecoderFault.NONE,
) {
    /** onFrame 과 release 가 겹치지 않게(겹치면 해제된 codec 에 dequeueInputBuffer → "Invalid to call at Released state"). */
    private val lock = Any()
    @Volatile private var released = false

    // 진단(5초마다 drainStats): 디코더 안에 들어가 있는 프레임 수의 최댓값, 앱이 버린 프레임 수.
    private val queuedIn = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var inQueueMax = 0
    private val lateDrops = java.util.concurrent.atomic.AtomicInteger(0)

    private val skips = java.util.concurrent.atomic.AtomicInteger(0)
    /** 늦게 붙어 받은 GOP 를 따라잡기: `Decoder catchup ms= frames= span_ms= backlog_max_ms=` 한 줄. */
    val catchup = io.github.tunameatball.scrcpyrelay.stats.GopCatchup()

    /** (in_queue_max, late_drop_n, render_skip_n) 을 내고 비운다. */
    fun drainStats(): Triple<Int, Int, Int> {
        val r = Triple(inQueueMax, lateDrops.getAndSet(0), skips.getAndSet(0))
        inQueueMax = queuedIn.get()
        return r
    }
    @Volatile private var lastRenderNs = 0L

    fun inQueueNow(): Int = queuedIn.get()

    /** 마지막 출력에서 지금까지(ms). 아직 없으면 -1. */
    fun msSinceLastOutput(): Long = if (lastRenderNs == 0L) -1 else (SystemClock.elapsedRealtimeNanos() - lastRenderNs) / 1_000_000
    private var codec: MediaCodec? = null
    private var drainThread: Thread? = null
    private var width = 0
    private var height = 0

    @Volatile var framesRendered = 0L
        private set

    /** 저지연 상태(정보 표시용): FEATURE_LowLatency 지원 여부와 퀄컴 벤더 키 적용 여부. */
    @Volatile var lowLatency: String? = null
        private set

    /** 실제로 켜진 디코더 옵션(`Session opts` 줄의 dec_opts). 아직 디코더가 없으면 null. */
    @Volatile var decOpts: String? = null
        private set

    /** SPS 패치 결과(sps_patch=…). */
    @Volatile var spsPatchState: String = if (opts.spsPatch) "pending" else "off"
        private set

    /** 디코더 start 가 끝난 시각(System.nanoTime). 아직이면 0. first_steps 의 dec_ready_ms 로. */
    @Volatile var readyAtNs = 0L
        private set

    /** 마지막 create 의 codec.start() ms. 아직이면 -1. first_steps 의 dec_start_ms 로. */
    @Volatile var startMs = -1L
        private set

    /** 지금 디코더 이름(정보 표시용). 아직 없으면 null. */
    @Volatile var name: String? = null
        private set

    /** 받는 영상의 코덱. 미리 만들기는 지난 연결의 코덱으로 하고, 붙으면 [setVideo] 가 맞춘다. */
    @Volatile var video = VideoCodec.H264
        private set

    /** 붙었다([setVideo]). 늦게 온 [prepare] 가 코덱과 크기를 지난 연결의 값으로 덮지 않게. */
    private var attached = false

    /** 이 연결의 코덱(attach OK). 미리 만든 디코더가 다른 코덱이면 버린다. */
    fun setVideo(v: VideoCodec): Unit = synchronized(lock) {
        attached = true
        if (v == video) return
        io.github.tunameatball.scrcpyrelay.log.AppLog.i("Decoder", "video codec=${v.label} pre_dropped=${if (codec != null) 1 else 0}")
        video = v
        prepared = false
        release()
        pending.clear()
        start.reset() // 다른 코덱의 디코더를 미리 만들다 실패한 것은 세지 않는다
    }

    /** H.265 를 풀지 못했다: 부르는 쪽이 H.264 로 다시 붙는다. */
    class H265Failed(cause: Exception) : java.io.IOException("h265 decoder: $cause", cause)

    private fun h265(e: Exception): Exception =
        if (video == VideoCodec.H265 && (e as? MediaCodec.CodecException)?.errorCode != DecoderStart.ERROR_RECLAIMED) H265Failed(e) else e

    /** 새 인코딩 세션. 크기만 기억하고, 디코더는 SPS 가 든 첫 패킷이 올 때 만든다. 미리 만든 디코더가 같은 크기면 그대로 쓴다. */
    fun onSession(meta: VideoPacket.Session): Unit = synchronized(lock) {
        catchup.reset() // 새 영상(공유 서버를 다시 띄움 포함): 그 GOP 를 따라잡기를 다시 잰다
        catchUpRender.session()
        if (codec != null && meta.width == width && meta.height == height) {
            if (prepared) io.github.tunameatball.scrcpyrelay.log.AppLog.i("Decoder", "pre_used size=${width}x$height")
            return
        }
        if (prepared && codec != null) io.github.tunameatball.scrcpyrelay.log.AppLog.i("Decoder", "pre_dropped size=${width}x$height meta=${meta.width}x${meta.height}")
        prepared = false
        release()
        pending.clear()
        width = meta.width
        height = meta.height
    }

    /** 미리 만든 디코더인지(세션 메타 크기와 맞으면 그대로 쓴다). */
    @Volatile private var prepared = false

    /** 만들기 실패 뒤 다시 하기·소프트웨어로 내려가기. 이 디코더(세션) 동안만. */
    private val start = DecoderStart()
    /** 디코더가 없는 동안 온 프레임(마지막 키프레임부터). */
    private class Pending(val data: ByteArray, val config: Boolean, val key: Boolean, val ptsUs: Long)
    private val pending = PendingGop<Pending>()

    /** 따라잡기 그리기 규칙(다시 맞추기 GOP 를 디코드만 하고 실시간에 닿으면 그린다). */
    private val catchUpRender = CatchUpRender()
    /** 끝난 다시 맞추기 수(Stats resync_n, 창마다 비운다). */
    private val resyncN = java.util.concurrent.atomic.AtomicInteger(0)
    fun takeResyncN(): Int = resyncN.getAndSet(0)

    /** 중계기에 다시 맞추기를 요청했다(받기 스레드): [targetPtsUs] 전 출력은 그리지 않는다. */
    fun catchUp(targetPtsUs: Long, why: String) =
        catchUpRender.catchUp(targetPtsUs, SystemClock.elapsedRealtime(), why)

    /** 소프트웨어 디코더로 내려갔으면 그 까닭(no_memory…). 정보·로그용. */
    @Volatile var fallbackWhy: String? = null
        private set

    /**
     * 서버를 띄우는 동안 지난 크기로 디코더를 미리 만들고 start 해 둔다. csd 없이 configure 하고 SPS·PPS 는 첫 키프레임
     * 패킷 안의 것(Redroid: [SPS, PPS, SEI, IDR] 한 패킷)으로 받는다. 첫 디코더 start 는 하드웨어 자원을 되찾느라
     * 수백 ms 가 걸릴 수 있어 기다리는 시간과 겹치게 한다. 실패하면 지금처럼 첫 SPS 에서 만든다. 다른 스레드에서 부른다.
     */
    fun prepare(w: Int, h: Int, v: VideoCodec): Unit = synchronized(lock) {
        if (released || attached || codec != null) return
        video = v
        width = w
        height = h
        try {
            create(null, software = false)
            prepared = true
        } catch (e: Exception) {
            // 하드웨어 실패 하나로 센다: 첫 키프레임이 오면 기다림이 지난 뒤 다시 만든다.
            val code = (e as? MediaCodec.CodecException)?.errorCode
            val step = start.onFail(SystemClock.elapsedRealtime())
            io.github.tunameatball.scrcpyrelay.log.AppLog.w("Decoder", "pre_failed size=${w}x$h why=${DecoderStart.why(code, e.message)} code=${code ?: "-"} " +
                "hw_fails=${start.hwFails} next=${stepName(step)} err=${io.github.tunameatball.scrcpyrelay.log.AppLog.q(e.toString().take(120))}")
            release()
        }
    }

    fun onFrame(frame: VideoPacket.Frame): Unit = synchronized(lock) {
        if (released) return
        fatal?.let { fatal = null; throw h265(it) }
        try {
            feed(frame)
        } catch (e: MediaCodec.CodecException) {
            io.github.tunameatball.scrcpyrelay.log.AppLog.w("Decoder", "codec_error diag=${e.diagnosticInfo} transient=${e.isTransient} recoverable=${e.isRecoverable} name=$name")
            throw h265(e)
        } catch (e: IllegalStateException) {
            // 끊는 중(release 뒤)이면 조용히 버린다. 그 밖엔 진짜 오류다.
            if (released || codec == null && video == VideoCodec.H264) return
            throw h265(e)
        }
    }

    private fun feed(frame: VideoPacket.Frame) {
        // Redroid 인코더는 플래그를 세우지 않으니 NAL 종류로 본다(scrcpy/VideoCodec.kt).
        val isKey = frame.keyFrame || video.hasKey(frame.data)
        // SPS 는 설정 패킷이나 키프레임 패킷에만 온다(Redroid: [SPS, PPS, SEI, IDR] 한 패킷).
        val data = if (video == VideoCodec.H264 && (frame.config || isKey)) patchSps(frame.data) else frame.data
        val c = codec
        if (c == null) {
            // 디코더가 없다: 마지막 SPS 키프레임부터 모아 두고(그 전은 버린다), 만들 수 있으면 만들어 모은 것을 차례대로 넣는다.
            val ps = video.csd(data)
            if (!pending.add(Pending(data, frame.config, isKey, frame.ptsUs), ps != null, data.size)) { lateDrops.incrementAndGet(); return }
            startFromPending()
            return
        }
        queue(c, data, frame.config, isKey, frame.ptsUs)
    }

    /** 다시 하기 타이머가 끝내 실패한 것(소프트웨어도 실패). 다음 onFrame 이 던져 세션을 끝낸다. */
    @Volatile private var fatal: Exception? = null
    private var retryThread: Thread? = null

    /**
     * (lock 안) 모은 프레임으로 디코더를 만들어 차례대로 넣는다. 기다릴 때면 타이머를 건다: 정지 화면이면 다음 패킷이 언제 올지 몰라
     * 패킷 도착만으로는 다시 하지 못한다(화면이 멈춰 있으면 패킷이 오지 않는다).
     */
    private fun startFromPending() {
        if (codec != null || released) return
        val now = SystemClock.elapsedRealtime()
        if (!start.canTry(now)) { scheduleRetry(start.waitMs(now)); return }
        val firstPs = pending.first()?.let { video.csd(it.data) } ?: return
        val made = tryCreate(firstPs) ?: run { scheduleRetry(start.waitMs(SystemClock.elapsedRealtime())); return }
        val backlog = pending.drain()
        if (start.hwFails > 0) io.github.tunameatball.scrcpyrelay.log.AppLog.i("Decoder", "start_ok hw_fails=${start.hwFails} software=${if (start.software) 1 else 0} " +
            "name=$name backlog_frames=${backlog.size} dropped_before=${pending.dropped}")
        // 플래그로 온 SPS/PPS 만의 패킷은 csd 로 이미 넣었다.
        for (p in backlog) if (!p.config) queue(made, p.data, config = false, isKey = p.key, ptsUs = p.ptsUs)
    }

    private fun scheduleRetry(waitMs: Long) {
        if (retryThread?.isAlive == true) return
        retryThread = Thread({
            try { Thread.sleep(waitMs) } catch (_: InterruptedException) { return@Thread }
            try {
                synchronized(lock) { retryThread = null; startFromPending() }
            } catch (e: Exception) {
                if (!released) fatal = e
            }
        }, "decoder-retry").apply { isDaemon = true; start() }
    }

    /**
     * 디코더를 만든다. 실패하면 [DecoderStart] 가 정한 대로: 기다렸다 다시(null), 소프트웨어로 지금, 또는 던져서 세션을 끝낸다.
     * 줄: `Decoder start_failed try= why= code= next=`, `Decoder fallback why= name= hw_tries=`.
     */
    private fun tryCreate(ps: List<ByteArray>): MediaCodec? {
        while (true) {
            try {
                return create(ps, software = start.software)
            } catch (e: Exception) {
                if (released) throw e
                val code = (e as? MediaCodec.CodecException)?.errorCode
                val why = DecoderStart.why(code, e.message)
                val wasSoftware = start.software
                val step = start.onFail(SystemClock.elapsedRealtime())
                io.github.tunameatball.scrcpyrelay.log.AppLog.w("Decoder", "start_failed try=${start.hwFails}${if (wasSoftware) " software=1" else ""} why=$why code=${code ?: "-"} " +
                    "next=${stepName(step)} err=${io.github.tunameatball.scrcpyrelay.log.AppLog.q(e.toString().take(120))}")
                when (step) {
                    is DecoderStart.Step.Retry -> return null
                    DecoderStart.Step.Software -> {
                        if (video == VideoCodec.H265) throw e // 소프트웨어로 풀기보다 H.264 하드웨어가 낫다
                        fallbackWhy = why
                        io.github.tunameatball.scrcpyrelay.log.AppLog.w("Decoder", "fallback why=$why name=${softwareName() ?: "-"} hw_tries=${start.hwFails}")
                    }
                    DecoderStart.Step.GiveUp -> throw e
                }
            }
        }
    }

    private fun stepName(s: DecoderStart.Step): String = when (s) {
        is DecoderStart.Step.Retry -> "retry_ms=${s.delayMs}"
        DecoderStart.Step.Software -> "software"
        DecoderStart.Step.GiveUp -> "give_up"
    }

    private fun decoderNames(): List<String> = runCatching {
        android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && video.mime in it.supportedTypes }.map { it.name }
    }.getOrDefault(emptyList())

    private fun softwareName(): String? = DecoderStart.pickSoftware(decoderNames())

    private fun queue(c: MediaCodec, data: ByteArray, config: Boolean, isKey: Boolean, ptsUs: Long) {
        val index = c.dequeueInputBuffer(500_000)
        if (index < 0) {
            lateDrops.incrementAndGet()
            return
        }
        val buf = c.getInputBuffer(index)!!
        buf.clear()
        buf.put(data)
        val flags = when {
            config -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
            isKey -> MediaCodec.BUFFER_FLAG_KEY_FRAME
            else -> 0
        }
        c.queueInputBuffer(index, 0, data.size, if (config) 0 else ptsUs, flags)
        if (!config) {
            catchup.onInput(ptsUs, SystemClock.elapsedRealtimeNanos() / 1e6)
            meter?.onDecoderInput(ptsUs, System.nanoTime())
            val q = queuedIn.incrementAndGet()
            if (q > inQueueMax) inQueueMax = q
        }
    }

    // SPS 패치: 같은 SPS 는 한 번만 고친다(키프레임마다 같은 SPS 가 온다). 실패하면 이 디코더에선 끈다.
    private var lastSps: ByteArray? = null
    private var lastPatched: ByteArray? = null

    private fun patchSps(data: ByteArray): ByteArray {
        if (spsPatchState == "off" || spsPatchState.startsWith("failed")) return data
        return try {
            io.github.tunameatball.scrcpyrelay.scrcpy.SpsPatch.patchPacket(data) { sps ->
                if (lastSps?.contentEquals(sps) == true) lastPatched!!
                else io.github.tunameatball.scrcpyrelay.scrcpy.SpsPatch.patch(sps).also { r ->
                    lastSps = sps; lastPatched = r.nal
                    spsPatchState = "on"
                    io.github.tunameatball.scrcpyrelay.log.AppLog.i("Decoder", "sps_patch num_ref=${r.numRefFrames} had_vui=${r.hadVui} had_restriction=${r.hadRestriction} " +
                        "old_reorder=${r.oldReorder ?: "-"} old_max_dec_buf=${r.oldMaxDecBuffering ?: "-"} sps=${hex(sps)} patched=${hex(r.nal)}")
                }.nal
            } ?: data
        } catch (e: Exception) {
            spsPatchState = "failed_${e.javaClass.simpleName}"
            io.github.tunameatball.scrcpyrelay.log.AppLog.w("Decoder", "sps_patch_failed err=${io.github.tunameatball.scrcpyrelay.log.AppLog.q(e.toString().take(120))} sps_hex=${hex(data.copyOf(minOf(data.size, 48)))}")
            data
        }
    }

    /** [ps] 가 null 이면 csd 없이(미리 만들기). [software] 면 소프트웨어 디코더(하드웨어 자원이 없을 때). */
    private fun create(ps: List<ByteArray>?, software: Boolean): MediaCodec {
        val createT0 = SystemClock.elapsedRealtime()
        val mime = video.mime
        val names = decoderNames()
        val swName = if (software) DecoderStart.pickSoftware(names) ?: throw IllegalStateException("no_software_decoder") else null
        val lowLatencyName = if (software) null else runCatching { DecoderLadder.preferLowLatency(names) }.getOrNull()
        val listedT = SystemClock.elapsedRealtime()
        fun newCodec() = when {
            swName != null -> MediaCodec.createByCodecName(swName)
            lowLatencyName != null -> MediaCodec.createByCodecName(lowLatencyName)
            else -> MediaCodec.createDecoderByType(mime)
        }
        var c = newCodec()
        val newT = SystemClock.elapsedRealtime()
        val qti = c.name.startsWith("c2.qti") || c.name.startsWith("OMX.qcom")
        val featureLowLatency = runCatching {
            c.codecInfo.getCapabilitiesForType(mime).isFeatureSupported(android.media.MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        }.getOrDefault(false)
        fun format(keys: List<String>) = MediaFormat.createVideoFormat(mime, width, height).apply {
            if (ps != null) {
                ps.forEachIndexed { i, b -> setByteBuffer("csd-$i", ByteBuffer.wrap(b)) }
            }
            if (DecoderLadder.LOW_LATENCY in keys) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            if (DecoderLadder.PRIORITY in keys) setInteger(MediaFormat.KEY_PRIORITY, 0) // 실시간
            if (DecoderLadder.OPERATING_RATE in keys) setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
            if (DecoderLadder.QTI_VENDOR in keys) {
                // 퀄컴 c2.qti 는 KEY_LOW_LATENCY 를 무시하고 벤더 키를 요구하는 경우가 많다(없으면 출력이 몇 프레임씩 밀린다).
                setInteger(QTI_LOW_LATENCY, 1)
                setInteger(QTI_PICTURE_ORDER, 1)
            }
        }
        // configure·start 가 던지면 이 codec 은 [codec] 에 들어가지 않아 release() 가 놓지 못한다: 여기서 놓는다.
        // 놓지 않으면 start 의 NO_MEMORY 뒤 하드웨어 디코더가 GC 될 때까지 남아 다음 시도도 막는다.
        var keys: List<String> = emptyList()
        var configuredT = 0L
        try {
        var used: List<String>? = null
        for (keys in DecoderLadder.steps(qti, opts.qtiRate)) {
            try {
                c.configure(format(keys), surface, null, 0)
                used = keys
                break
            } catch (e: Exception) {
                io.github.tunameatball.scrcpyrelay.log.AppLog.w("Decoder", "configure_retry name=${c.name} keys=${keys.joinToString("+").ifEmpty { "none" }} " +
                    "err=${io.github.tunameatball.scrcpyrelay.log.AppLog.q(e.toString().take(120))}")
                quietly { c.release() }
                c = newCodec()
            }
        }
        if (used == null) c.configure(format(emptyList()), surface, null, 0).also { used = emptyList() }
        keys = used!!
        listenRendered(c)
        configuredT = SystemClock.elapsedRealtime()
        if (!software) fault.beforeStart()
        c.start()
        } catch (e: Exception) {
            val failedName = runCatching { c.name }.getOrDefault("-")
            quietly { c.release() }
            renderThread?.quitSafely()
            renderThread = null
            io.github.tunameatball.scrcpyrelay.log.AppLog.w("Decoder", "start_released name=$failedName err=${io.github.tunameatball.scrcpyrelay.log.AppLog.q(e.toString().take(120))}")
            throw e
        }
        val startedT = SystemClock.elapsedRealtime()
        readyAtNs = System.nanoTime()
        startMs = startedT - configuredT
        codec = c
        name = c.name
        lowLatency = buildString {
            append(if (featureLowLatency) "LL" else "noLL")
            if (DecoderLadder.QTI_VENDOR in keys) append("+qti")
        }
        decOpts = keys.joinToString("+").ifEmpty { "none" }
        io.github.tunameatball.scrcpyrelay.log.AppLog.i("Decoder", "created name=${c.name} video=${video.label} size=${width}x$height ms=${SystemClock.elapsedRealtime() - createT0} result=ok feature_low_latency=$featureLowLatency " +
            "qti_keys=${if (DecoderLadder.QTI_VENDOR in keys) "applied" else if (qti) "failed_removed" else "n/a"} dec_opts=$decOpts " +
            "low_latency_variant=${lowLatencyName ?: "-"} ${vendorParams(c)} ${phaseFields(createT0, listedT, newT, configuredT, startedT)} pre=${ps == null}")
        drainThread = Thread({ drain(c) }, "decoder-out").apply { isDaemon = true; start() }
        Log.i(TAG, "디코더 ${c.name} ${width}x$height")
        return c
    }

    /** 표시 콜백을 받는 스레드(디코더마다 하나). 콜백은 몰아서·늦게 올 수 있지만 시각은 실제 표시 시각이다. */
    private var renderThread: android.os.HandlerThread? = null

    private fun listenRendered(c: MediaCodec) {
        val m = meter ?: return
        val t = android.os.HandlerThread("decoder-rendered").apply { start() }
        renderThread = t
        runCatching {
            c.setOnFrameRenderedListener({ _, ptsUs, nanoTime -> m.onRendered(ptsUs, nanoTime) }, android.os.Handler(t.looper))
        }.onFailure { io.github.tunameatball.scrcpyrelay.log.AppLog.caught("decoder_rendered_listener", it); t.quit(); renderThread = null }
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        // 처음 붙을 때 받은 GOP: 첫 키는 그리고, 따라잡기 전 출력은 디코드만 한다(빨리감기처럼 보이지 않게). 마지막 하나는 붙들어 둔다.
        val outputs = io.github.tunameatball.scrcpyrelay.stats.CatchupOutputs(catchup,
            show = { idx, pts -> render(c, idx, pts) },
            discard = { idx, pts ->
                c.releaseOutputBuffer(idx, false)
                onSkipped(pts) // 일부러 그리지 않은 것이라 드롭으로 세지 않는다
                skips.incrementAndGet()
            })
        try {
            while (codec === c) {
                val index = c.dequeueOutputBuffer(info, 20_000)
                if (index < 0 && codec === c) outputs.onIdle(SystemClock.elapsedRealtimeNanos() / 1e6)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    io.github.tunameatball.scrcpyrelay.log.AppLog.i("Decoder", "format_changed fmt=${io.github.tunameatball.scrcpyrelay.log.AppLog.q(c.outputFormat.toString().take(300))}")
                }
                if (index >= 0) {
                    queuedIn.updateAndGet { if (it > 0) it - 1 else 0 }
                    var idx = index
                    var pts = info.presentationTimeUs
                    var outN = 1
                    if (opts.renderLatest) {
                        // 출력 큐를 끝까지 비우고 마지막 것만 낸다. 앞의 것은 render=false 로 버린다(늦게 몰려온 프레임이 화면 큐에 쌓이지 않게).
                        while (true) {
                            val next = c.dequeueOutputBuffer(info, 0)
                            if (next == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                            if (next < 0) break
                            c.releaseOutputBuffer(idx, false)
                            onSkipped(pts)
                            skips.incrementAndGet()
                            queuedIn.updateAndGet { if (it > 0) it - 1 else 0 }
                            idx = next; pts = info.presentationTimeUs
                            outN++
                        }
                    }
                    // 다시 맞춘 GOP 의 따라잡기·이미 그린 것보다 이른 출력은 디코드만 하고 그리지 않는다(마지막 화면 유지).
                    val draw = catchUpRender.decide(pts, SystemClock.elapsedRealtime())
                    catchUpRender.takeDone()?.let { d ->
                        if (!d.timedOut) resyncN.incrementAndGet()
                        io.github.tunameatball.scrcpyrelay.log.AppLog.i("Video", "resync why=${d.why} ms=${d.ms} catchup_n=${d.catchupN} old_n=${d.oldN} " +
                            "result=${if (d.timedOut) "timeout" else "done"}")
                    }
                    if (draw == CatchUpRender.Out.CATCHUP || draw == CatchUpRender.Out.OLD) {
                        c.releaseOutputBuffer(idx, false)
                        skips.incrementAndGet()
                        continue
                    }
                    val now = SystemClock.elapsedRealtimeNanos()
                    val drawn = outputs.onOutput(idx, pts, now / 1e6, outN)
                    catchup.takeResult()?.let { r ->
                        io.github.tunameatball.scrcpyrelay.log.AppLog.i("Decoder", "catchup ms=${r.ms} frames=${r.frames} span_ms=${r.spanMs} backlog_max_ms=${r.backlogMaxMs} " +
                            "skip_n=${catchup.skipN} why=${catchup.why}")
                    }
                    if (!drawn) lastRenderNs = now // 첫 키 화면을 일부러 두는 동안은 멈춤(render gap)으로 세지 않는다
                }
            }
        } catch (e: MediaCodec.CodecException) {
            // 이 뒤 출력 고리는 끝난다(다시 만들지 않는다): 그때 입력 줄에 남은 수를 함께.
            io.github.tunameatball.scrcpyrelay.log.AppLog.w("Decoder", "codec_error_out diag=${e.diagnosticInfo} transient=${e.isTransient} recoverable=${e.isRecoverable} name=$name " +
                "in_q=${queuedIn.get()} drain_end=1")
        } catch (_: IllegalStateException) {
            // release() 와 겹치면 난다. 끝내면 된다. 놓기 전인데 났으면 조용히 버리지 않고 한 줄.
            if (!released && codec === c) io.github.tunameatball.scrcpyrelay.log.AppLog.w("Decoder", "drain_end reason=illegal_state in_q=${queuedIn.get()} name=$name")
        }
    }

    /** (출력 스레드) 출력 하나를 화면에 낸다. */
    private fun render(c: MediaCodec, idx: Int, pts: Long) {
        val now = SystemClock.elapsedRealtimeNanos()
        if (lastRenderNs > 0) {
            val gapMs = (now - lastRenderNs) / 1_000_000
            if (gapMs >= RENDER_GAP_STALL_MS) onRenderGap(gapMs)
        }
        lastRenderNs = now
        onOutput(pts, now)
        if (opts.renderLatest) c.releaseOutputBuffer(idx, System.nanoTime())
        else c.releaseOutputBuffer(idx, true)
        framesRendered++
    }

    /** 이 디코더를 끝낸다. onFrame 이 도는 중이면 끝나기를 기다린다(lock). 다시 쓰지 않는다. */
    fun shutdown() {
        released = true
        retryThread?.interrupt()
        synchronized(lock) { release() }
    }

    fun release() {
        val c = codec ?: return
        codec = null
        prepared = false
        lastRenderNs = 0L
        queuedIn.set(0)
        io.github.tunameatball.scrcpyrelay.log.AppLog.i("Decoder", "released name=$name")
        drainThread?.join(200)
        drainThread = null
        quietly { c.stop() }
        quietly { c.release() }
        renderThread?.quitSafely()
        renderThread = null
    }

    companion object {
        private const val TAG = "RV.VideoDecoder"

        /** 이 이상 화면 프레임이 비면 Stall kind=render 로 남긴다. */
        const val RENDER_GAP_STALL_MS = 250L
        const val QTI_LOW_LATENCY = "vendor.qti-ext-dec-low-latency.enable"
        const val QTI_PICTURE_ORDER = "vendor.qti-ext-dec-picture-order.enable"

        /**
         * `Decoder created` 끝에 붙이는 단계별 ms: 코덱 목록(list)·만들기(new)·configure(사다리 재시도 포함)·start.
         * 하드웨어 디코더 자원이 모자라면(logcat 의 NO_MEMORY) start 가 되찾기를 기다려 수백 ms 가 걸릴 수 있다: 어느 단계가 늦었는지 칸으로 가른다.
         */
        fun phaseFields(t0: Long, listed: Long, made: Long, configured: Long, started: Long): String =
            "list_ms=${listed - t0} new_ms=${made - listed} configure_ms=${configured - made} start_ms=${started - configured}"

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

        /** 디코더가 실제로 받는 벤더 키(Android 12+ getSupportedVendorParameters). 퀄컴 키를 받는지와 저지연 관련 키 수. */
        fun vendorParams(c: MediaCodec): String {
            if (android.os.Build.VERSION.SDK_INT < 31) return "vendor_params=n/a"
            val all = runCatching { c.supportedVendorParameters }.getOrElse { return "vendor_params=err" }
            val latency = all.filter { "latency" in it || "picture-order" in it }
            return "vendor_params_n=${all.size} qti_low_latency_key=${QTI_LOW_LATENCY.removePrefix("vendor.") in all.map { it.removePrefix("vendor.") }} " +
                "latency_keys=${latency.joinToString(",").ifEmpty { "-" }}"
        }
    }
}
