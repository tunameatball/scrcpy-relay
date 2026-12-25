package io.github.tunameatball.scrcpyrelay.session

import io.github.tunameatball.scrcpyrelay.notice.AfterReconnect
import io.github.tunameatball.scrcpyrelay.notice.Notice
import android.app.Activity
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import io.github.tunameatball.scrcpyrelay.OwnSettings
import io.github.tunameatball.scrcpyrelay.Errors
import io.github.tunameatball.scrcpyrelay.LatencyOpts
import io.github.tunameatball.scrcpyrelay.R
import io.github.tunameatball.scrcpyrelay.DecoderFault
import io.github.tunameatball.scrcpyrelay.VideoDecoder
import io.github.tunameatball.scrcpyrelay.connect.TransportPref
import io.github.tunameatball.scrcpyrelay.connect.TransportSelector
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.log.LogSync
import io.github.tunameatball.scrcpyrelay.quietly
import io.github.tunameatball.scrcpyrelay.scrcpy.ControlWriter
import io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec
import io.github.tunameatball.scrcpyrelay.scrcpy.ScrcpySession
import io.github.tunameatball.scrcpyrelay.scrcpy.Transport
import io.github.tunameatball.scrcpyrelay.scrcpy.VideoPacket
import io.github.tunameatball.scrcpyrelay.stats.FrameStats
import io.github.tunameatball.scrcpyrelay.stats.InputStats
import io.github.tunameatball.scrcpyrelay.vpn.WgPath
import java.io.File

/**
 * 보기 화면의 연결 고리.
 * 세션 열기 → 패킷 읽기·디코드 → 끝나면 [ReconnectPolicy] 로 다음을 정한다. 화면 일은 [Host] 로 넘긴다.
 * 고리는 코루틴(Dispatchers.IO)에서 돈다. 막히는 부분(소켓 읽기)은 runInterruptible 이라 [stop] 의 취소가
 * 그 안의 sleep 을 깨운다. 읽기는 [closeAll] 이 소켓을 닫아 깨운다.
 */
class SessionController(
    private val a: Activity,
    private val host: Host,
    val serverHost: String,
    val port: Int,
    /** 이 기기의 접두. 중계기가 같은 접두의 옛 시청자를 닫고, 로그 폴더 이름에 쓴다. */
    private val devicePrefix: Int,
    /** 첫 화면의 [연결] 시각·닿기 ms(Connect done 줄, 첫 세션만). */
    @Volatile private var connectT0: Long,
    private val connectReachMs: Long,
    /** 첫 화면이 넘긴 중계기 주소·포트(시험용 debug_latency relay= 가 있으면 그것을 쓴다). */
    private val relayExtra: Pair<String?, Int>,
) {
    /** 화면이 해 줄 일. 부르는 스레드는 연결 고리다(화면 스레드로 넘기는 것은 구현 쪽 일). */
    interface Host {
        fun surface(): Surface
        fun showStatus(text: String?, detail: String? = null)
        /** 세션 메타: 영상 크기와 방향(화면 스레드로 넘긴다). */
        fun onVideoSize(width: Int, height: Int)
        /** 첫 그림이 나왔다(메뉴 안내). */
        fun onFirstFrame()
        /** 다음 전송 길로 내려갔다(토스트). */
        fun onTransportFallback(label: String)
        /** 중계기에 붙었다: 지금 걸린 설정([own])을 보인다. [rememberFps] 는 0.2.x 중계기의 fps 가 이 기기 설정과 다를 때만(저장까지 맞춘다). */
        fun onSharedSettings(rememberFps: Int?)
        /** 상태 알림을 띄운다. [arg] 는 글에 넣을 말, [extra] 는 로그 칸. */
        fun onNotice(n: io.github.tunameatball.scrcpyrelay.notice.Notice, arg: String = "", extra: String = "")
        /** 공유 설정 적용(HELLO bit3)이 받아들여졌다. */
        fun onSharedApplied()
        /** 짧은 세션이 이어져 다시 연결을 멈춘다: 연결 화면으로 돌아간다. */
        fun onGiveUp(message: String)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    @Volatile var session: ScrcpySession? = null; private set
    /** Surface 가 있는지. 연결 고리는 이것이 true 가 될 때까지 기다린다. */
    val surfaceReady = MutableStateFlow(false)
    @Volatile var running = false; private set

    // 정보 표시용 통계(연결 고리가 쓰고 화면이 1초마다 읽는다).
    @Volatile var statBytes = 0L; private set
    @Volatile var currentDecoder: VideoDecoder? = null; private set
    /** 렉 구간 진단(src·net·out, 최근 5초). 정보 칩과 로그(logcat 태그 RV.RedroidStats)에 보인다. */
    val frameStats = FrameStats()

    /** 영상 fps: 붙기 전에는 이 기기의 설정, 붙으면 떠 있는 서버의 값. */
    @Volatile var maxFps: Int = 60
    /** 프레임 수·비트레이트의 걸린 값. 새 보기 화면은 비어 있어 이 기기의 기억으로 시작한다. */
    @Volatile var own = OwnSettings.State()
    private var stoppedAtMs = 0L
    /** 지난번에 보던 것과 다시 붙는 까닭(연결 고리만): 첫 그림이 나오면 무엇을 알릴지 정한다. */
    private var seen: AfterReconnect.Seen? = null
    private var why = AfterReconnect.Why.OURS
    /** 소리 켜기(화면이 정하고 저장한다). */
    @Volatile var audioOn = true
    /** 이 기기가 받을 소리 압축(raw·flac·opus, 기본 opus). 화면이 정한다. */
    @Volatile var audioCodec = io.github.tunameatball.scrcpyrelay.audio.AudioCodecDefault.DEFAULT
    /** 지연 줄이기 옵션. 시험 때 debug_latency 로 바꾼다. */
    @Volatile var latency = LatencyOpts()
    /** 인코더 옵션으로 첫 화면을 못 냈다: 이 화면이 끝날 때까지 옵션 없이 붙는다. */
    @Volatile var encOptsFailed = false
    @Volatile private var settingChanged = false
    /** 다음 연결에서 공유 서버 설정을 이 값으로 바꾸라고(HELLO bit3) 보낸다: fps·소리 압축을 바꿨을 때. */
    @Volatile private var applyShared = false
    /** 설정을 바꿔 다시 붙는 중일 때 보일 문구(fps·소리·방식). */
    @Volatile private var changingText: String? = null
    @Volatile var audioPlayer: io.github.tunameatball.scrcpyrelay.audio.AudioPlayer? = null; private set
    @Volatile private var avSync = io.github.tunameatball.scrcpyrelay.audio.AvSync()

    /**
     * 지금 쓰는 길. 처음엔 사용자가 고른 방식(udp → udp, tcp → tcp-relay), 중계기에 못 붙으면 다음으로 내려가고
     * 이 화면이 끝날 때까지 그대로 둔다(다음 연결은 다시 고른 방식부터).
     */
    private val transport = TransportSelector()

    @Volatile var disconnectRequested = false; private set
    @Volatile var endLogged = false; private set
    @Volatile var endLoggedAt = 0L; private set
    @Volatile var everConnected = false; private set
    @Volatile var closeReason: String? = null
    @Volatile private var lastError: String? = null
    @Volatile private var serverMs = 0L
    @Volatile private var firstOutNs = 0L
    /** 폰 화면(Surface) 크기가 바뀐 시각(first_steps 의 surface_change_ms). */
    @Volatile var lastSurfaceChangeNs = 0L
    @Volatile private var stuckSeen = false
    @Volatile private var lastPacketNs = 0L
    /** 지금 세션의 중계기 세션 id(16진 8자리, 없으면 `-`). Session·Stall 줄의 relay_id. */
    @Volatile var relayId: String = "-"; private set
    /** 이 화면에서 중계기가 attach 에 답한 적이 있다(첫 화면 없이 닫힐 때 로그를 바로 올릴 수 있나). */
    @Volatile var relayReached = false; private set
    /** 이 화면에서 첫 화면 없이 끝난 세션의 로그를 한 번 올렸다. */
    private var noFramesSynced = false
    /** 지난 영상 프레임의 pts(µs). 세션 처음·새 세션이면 -1. */
    @Volatile private var lastPtsUs = -1L
    private var firstConnect = true

    /** 멈춤 줄·세션 요약. */
    val rec by lazy {
        io.github.tunameatball.scrcpyrelay.stats.SessionRecorder(a.applicationContext, closing = { disconnectRequested }, maxFps = { maxFps },
            decoder = { currentDecoder }, relayId = { relayId })
    }

    val inputStats = InputStats()
    private var controlExec: java.util.concurrent.ThreadPoolExecutor? = null
    private var lastUidRx = -1L
    private var lastUidTx = -1L

    fun startTransport() = transport.start(Transport.of(latency.transport), TransportPref.get(a))

    fun trail(): String = transport.trail()

    private fun relayAddr(): Pair<String, Int> = TransportSelector.relayAddr(
        latency.relay, relayExtra.first, relayExtra.second, serverHost, io.github.tunameatball.scrcpyrelay.relay.RelayProtocol.PORT)

    /** 이 길이 안 된다: 다음 길로 내려가 로그와 화면에 알린다. 더 내려갈 데가 없으면 false. */
    private fun fallBack(reason: String, relayDown: Boolean = false, afterMs: Long = -1): Boolean {
        val from = transport.now
        val next = transport.fallBack(relayDown) ?: return false
        AppLog.w("Session", "transport_fallback from=${from.label} to=${next.label} reason=${AppLog.q(reason)} after_ms=${if (afterMs >= 0) afterMs else "-"}")
        host.onTransportFallback("TCP")
        return true
    }

    /** 화면이 보이기 시작했다(onStart): 고리를 띄운다. */
    fun start() {
        running = true
        why = AfterReconnect.Why.OURS
        if (stoppedAtMs > 0 && SystemClock.elapsedRealtime() - stoppedAtMs > OwnSettings.AWAY_MS) own = OwnSettings.State()
        controlExec = java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS, java.util.concurrent.LinkedBlockingQueue())
        job = scope.launch(CoroutineName("scrcpy-connect")) {
            // 어디서 걸려도 프로세스가 죽지 않게 한 번 더 받는다.
            try { loop() } catch (_: kotlinx.coroutines.CancellationException) { AppLog.i("Session", "connect_loop_interrupted") }
            catch (t: Throwable) { AppLog.caught("connect_loop", t) }
        }
    }

    /** 화면을 벗어났다(onStop): 세션을 닫고 고리를 끝낸다. 소켓이 닫히면 중계기가 이 시청자를 뗀다(공유 서버는 중계기가 관리). */
    fun stop(reason: String) {
        running = false
        stoppedAtMs = SystemClock.elapsedRealtime()
        controlExec?.shutdownNow()
        controlExec = null
        close(reason)
        job?.cancel()
        job = null
    }

    /** 다른 스레드에서 세션을 닫는다(설정 바꿈·끊기·캡처 다시 시작). 읽기가 깨어 고리가 다음으로 간다. */
    fun close(reason: String) {
        scope.launch(CoroutineName("scrcpy-close")) { closeAll(reason) }
    }

    /**
     * fps·소리·연결 방식을 바꿨다: [text] 를 보이며 기다리지 않고 다시 붙는다. [shared] 면(fps·소리 압축) 공유 서버 설정을 바꾸라고 보낸다
     * — 다른 시청자에게도 걸린다.
     */
    fun restartForSetting(reason: String, text: String, shared: Boolean = false) {
        changingText = text
        settingChanged = true
        if (shared) applyShared = true
        close(reason)
    }

    /** 아직 붙은 적이 없을 때 끊기: 표시만 한다(화면이 바로 닫히고 onStop 이 세션을 닫는다). */
    fun markDisconnect() { disconnectRequested = true }

    /** 사용자가 끊는다(뒤로·연결 끊기). 고리가 끝 줄을 남기면 [endLogged] 가 선다. */
    fun requestDisconnect(): Boolean {
        if (disconnectRequested) return false
        disconnectRequested = true
        if (closeReason == null) closeReason = "연결 끊기(사용자)"
        close("연결 끊기(사용자)")
        return true
    }

    /** 세션을 닫는다. [reason] 은 Session end 줄에 남는다 — 처음 정한 이유만 남긴다. */
    fun closeAll(reason: String? = null) {
        if (reason != null && closeReason == null) closeReason = reason
        // 소리를 먼저 닫는다: 세션 소켓이 먼저 닫히면 소리 읽기가 그 예외를 고장으로 남긴다.
        audioPlayer?.close()
        val s = session
        session = null
        quietly { s?.close() }
    }

    /** Surface 가 사라지기 직전(동기): 디코더를 먼저 멈추고 놓는다. 걸린 ms. */
    fun onSurfaceDestroyed(): Long {
        surfaceReady.value = false
        val t0 = SystemClock.elapsedRealtime()
        currentDecoder?.shutdown()
        val ms = SystemClock.elapsedRealtime() - t0
        closeAll("Surface 파괴")
        return ms
    }

    /** 조작 줄에 앞서 넣은 보내기가 끝난 뒤 [r] 를 돌린다(입력 수에 세지 않는다). 세션이 없으면 바로. 로그 줄 차례 맞추기용. */
    fun afterControl(r: Runnable) {
        val exec = controlExec
        if (session == null || exec == null) r.run() else exec.execute(r)
    }

    fun sendControl(kind: InputStats.Kind = InputStats.Kind.KEY, action: (ControlWriter) -> Unit) {
        val s = session ?: return
        val exec = controlExec ?: return
        inputStats.queued(kind, exec.queue.size)
        exec.execute {
            val t0 = SystemClock.elapsedRealtime()
            runCatching { action(s.controlWriter) }.onFailure { AppLog.caught("control_write", it) }
            inputStats.wrote(SystemClock.elapsedRealtime() - t0)
        }
    }

    private suspend fun loop() {
        var st = ReconnectPolicy.State(quickFails = 0, attempt = 0)
        var afterStuck = false
        while (running) {
            // onStop 의 취소가 이 기다림을 끝낸다.
            surfaceReady.first { it }
            if (!running) break
            val quick = afterStuck // capture_reset·설정 바꿈 뒤 바로 다시 붙는 세션
            val next = runInterruptible { once(st, quick).also { st = it.second }.first }
            when (next) {
                ReconnectPolicy.Next.UserDisconnect, ReconnectPolicy.Next.Stopped, is ReconnectPolicy.Next.GiveUp -> break
                ReconnectPolicy.Next.TransportSwitched, ReconnectPolicy.Next.SettingChanged -> afterStuck = true
                is ReconnectPolicy.Next.CaptureReset -> { if (next.backoffMs > 0) delay(next.backoffMs); afterStuck = true }
                is ReconnectPolicy.Next.Retry -> { afterStuck = false; delay(next.sleepMs) }
                is ReconnectPolicy.Next.RelayDown -> { afterStuck = false; delay(next.sleepMs) }
            }
        }
    }

    /** 세션 하나: 열기 → 읽기 → 끝 줄 → 다음 정하기. 막히는 일만 하고 기다림(delay)은 [loop] 가 한다. */
    private fun once(prev: ReconnectPolicy.State, quickReconnect: Boolean): Pair<ReconnectPolicy.Next, ReconnectPolicy.State> {
        if (!quickReconnect) host.showStatus(
            a.getString(if (prev.attempt == 0) R.string.session_connecting else R.string.session_reconnecting),
            if (prev.attempt == 0) "$serverHost:$port" else lastError,
        )
        var attempt = prev.attempt
        var decoder: VideoDecoder? = null
        // 전송 개선 전후를 견줄 수치: 도착 지연, 키프레임·크기, 디코드→표시. 세션마다 새로.
        val m = io.github.tunameatball.scrcpyrelay.stats.StreamMeter()
        val lag = io.github.tunameatball.scrcpyrelay.notice.LagDetector()
        val opts = if (encOptsFailed) latency.withoutEnc() else latency
        var headerOk = false // 서버가 떠서 헤더까지 왔다(옵션 탓 판단은 이 뒤의 실패만)
        var transportSwitched = false
        var relayDownSeen = false
        var linkTotals = io.github.tunameatball.scrcpyrelay.scrcpy.MediaLink.EMPTY_STATS
        var opened: ScrcpySession? = null // 끊기가 session 을 먼저 비워도 요약을 내려고
        var stuck: Boolean
        stuckSeen = false
        closeReason = null
        relayId = "-"
        var errorSeen = false
        var errorCause: String? = null
        var openedAtNs = 0L // 세션을 연 때(elapsedRealtimeNanos, 아직 패킷이 없을 때 멈춤 감시의 기준)
        var watch: Job? = null
        val sessionStart = System.nanoTime()
        var framesInSession: Long
        if (!firstConnect) ensureReachable()
        firstConnect = false
        try {
            avSync = io.github.tunameatball.scrcpyrelay.audio.AvSync()
            val sync = avSync
            // 디코더는 서버를 띄우기 전에 만들어 두고, 지난 크기로 미리 start 한다. 크기가 다르면 세션 메타에서 다시 만든다.
            val dec = VideoDecoder(
                host.surface(),
                onOutput = { pts, at ->
                    if (firstOutNs == 0L) {
                        firstOutNs = System.nanoTime()
                        // 첫 그림이 나오면 바로 상태 글을 내린다. 아래 '첫 화면' 처리는 다음 패킷이 와야 돌아서, 정지 화면이면 늦게 내려갔다.
                        host.showStatus(null)
                    }
                    frameStats.onOutput(pts, at)
                    sync.onVideoDrawn(pts, at / 1000)
                    rec.onOutput(at)
                },
                onRenderGap = { gap -> rec.renderGap(gap) },
                meter = m,
                opts = opts,
                onSkipped = { pts -> frameStats.onSkipped(pts) },
                fault = DecoderFault.fromDebugFile(a),
            )
            decoder = dec
            currentDecoder = dec
            if (opts.preDecoder) {
                val (pw, ph) = lastVideoSize()
                val pv = lastVideoCodec()
                Thread({ dec.prepare(pw, ph, pv) }, "decoder-prepare").apply { isDaemon = true; start() }
            }
            val openT0 = SystemClock.elapsedRealtime()
            val (rHost, rPort) = relayAddr()
            val apply = applyShared
            val mem = OwnSettings.mem(a.getSharedPreferences("main", android.content.Context.MODE_PRIVATE))
            val send = own.toSend(mem)
            maxFps = send.fps
            val codecs = io.github.tunameatball.scrcpyrelay.VideoCaps.bits(a)
            AppLog.i("Config", "own_send fps=${send.fps} bitrate_kbps=${send.kbps} codec_pref=${send.codec} codecs=$codecs mem=${mem.fps}/${mem.kbps}/${mem.codec} live=${own.live != null} apply=$apply")
            val s = ScrcpySession.open(
                relayHost = rHost,
                relayPort = rPort,
                devicePrefix = devicePrefix,
                transport = transport.now,
                audio = audioOn,
                want = io.github.tunameatball.scrcpyrelay.relay.RelayProtocol.Shared(maxFps, audioCodec),
                apply = apply,
                settings = io.github.tunameatball.scrcpyrelay.relay.RelayProtocol.Settings(bitrateKbps = send.kbps, codecs = codecs, codecPref = send.codec, ownIfAlone = true),
                log = { msg ->
                    when {
                        msg.startsWith("server: ") -> AppLog.i("Server", "out stream=stdout line=${AppLog.q(msg.removePrefix("server: "))}")
                        msg.startsWith("server! ") -> AppLog.i("Server", "out stream=stderr line=${AppLog.q(msg.removePrefix("server! "))}")
                        else -> {
                            // 단계 칸: 문장은 msg= 그대로, name= ms= at_ms= 는 따옴표 밖에.
                            val (mm, f) = msg.split(io.github.tunameatball.scrcpyrelay.scrcpy.StepLog.SEP, limit = 2).let { it[0] to it.getOrNull(1) }
                            AppLog.i("Connect", "step msg=${AppLog.q(mm)}" + (f?.let { " ${it.trim()}" } ?: ""))
                        }
                    }
                },
            )
            serverMs = SystemClock.elapsedRealtime() - openT0
            if (apply) { applyShared = false; host.onSharedApplied() }
            // 공유 서버의 실제 설정(다른 시청자가 먼저 정했을 수 있다)에 표시를 맞춘다. 캡처 멈춤은 중계기가 서버를 다시 띄워 처리한다.
            s.shared?.let { sh ->
                AppLog.i("Session", "shared fps=${sh.maxFps} audio_codec=${sh.audioCodec} viewers=${s.viewers} applied=$apply")
                val used = (s.link as? io.github.tunameatball.scrcpyrelay.relay.RelayLink)?.ok?.applied
                AppLog.i("Session", "own " + (used?.let { "bitrate_kbps=${it.bitrateKbps} cap=${it.capSupported} encoder=${it.encoder.ifEmpty { "default" }} pick=${it.pick ?: "-"} video=${s.video.label} avail=${it.codecAvail} why=${it.codecWhy}" } ?: "none"))
                // 붙는 사이에 사용자가 바꿨으면(settingChanged) 곧 다시 붙는다: 그때 실을 값을 이 답으로 덮지 않는다.
                if (!settingChanged) {
                    own = OwnSettings.onOk(mem, send, sh.maxFps, used, s.video)
                    host.onSharedSettings(sh.maxFps.takeIf { used == null && it != maxFps })
                }
                maxFps = sh.maxFps
                if (sh.audioCodec != audioCodec) AppLog.i("Session", "audio_codec_fallback want=$audioCodec got=${sh.audioCodec}")
            }
            dec.setVideo(s.video)
            saveVideoCodec(s.video)
            session = s
            opened = s
            // 다시 맞추기: 중계기에 요청을 보내면 디코더가 따라잡는 동안 그리지 않는다(중계기가 받지 않으면 요청도 없다).
            (s.link as? io.github.tunameatball.scrcpyrelay.relay.RelayLink)?.let { l ->
                l.onResync = { target, why -> dec.catchUp(target, why) }
                AppLog.i("Session", "resync_support relay=${if (l.ok.resync) 1 else 0}")
            }
            headerOk = true
            relayId = s.relayId
            relayReached = true
            openedAtNs = SystemClock.elapsedRealtimeNanos()
            watch = startStallWatch(s, openedAtNs)
            s.link.startControlDrain()
            audioPlayer = s.audio?.let { src ->
                io.github.tunameatball.scrcpyrelay.audio.AudioPlayer(src, sync,
                    targetMs = { io.github.tunameatball.scrcpyrelay.audio.TargetController.initialFor(io.github.tunameatball.scrcpyrelay.log.DeviceMonitor.brief) },
                    burstFrames = audioProperty(android.media.AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER),
                    outSampleRate = audioProperty(android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE),
                    soundInfo = { gain -> io.github.tunameatball.scrcpyrelay.log.SoundState.startLine(a.applicationContext, gain) },
                ).also { it.start() }
            }
            frameStats.reset()
            frameStats.frameIntervalMs = 1000.0 / maxFps
            lastPacketNs = 0L; lastPtsUs = -1L; rec.firstFrameAtMs = 0L
            var shown = false
            val t0 = System.nanoTime()
            firstOutNs = 0L
            var metaNs = 0L; var cfgNs = 0L; var idrNs = 0L; var firstPktNs = 0L
            var lastLog = t0
            var lastFrames = 0L
            var packets = 0L
            var bytes = 0L
            rec.reset()
            while (running && !disconnectRequested) {
                val now = System.nanoTime()
                if (now - lastLog > 5_000_000_000L) {
                    val sum = frameStats.summary(SystemClock.elapsedRealtimeNanos())
                    Log.i(STATS_TAG, FrameStats.format(sum).replace("\n", " | "))
                    val n = dec.framesRendered
                    val secs = (now - lastLog) / 1e9
                    val f = io.github.tunameatball.scrcpyrelay.stats.Fmt::d1
                    val net = io.github.tunameatball.scrcpyrelay.stats.NetKind.of(io.github.tunameatball.scrcpyrelay.log.DeviceMonitor.brief)
                    rec.accumulateWindow((n - lastFrames) / secs, bytes, sum.srcGaps, net)
                    AppLog.i("Stats", "fps_setting=$maxFps net=$net transport=${s.transport.label} recv_fps=${f(packets / secs)} render_fps=${f((n - lastFrames) / secs)} " +
                        "src_gap_n=${sum.srcGaps} src_max_ms=${f(sum.srcMax)} net_avg_ms=${f(sum.netAvg)} net_p95_ms=${f(sum.netP95)} " +
                        "jitter_p95_ms=${f(sum.jitterP95)} dec_avg_ms=${f(sum.latencyAvg)} dec_p95_ms=${f(sum.latencyP95)} drops=${sum.drops} " +
                        "net_max_ms=${f(sum.netMax)} dec_max_ms=${f(sum.latencyMax)} render_gap_max_ms=${f(sum.outMax)} " +
                        "bytes=$bytes mbps=${f(bytes * 8 / secs / 1e6)} " + m.windowFields() + " " + s.link.windowStats() + " " + extraStats(dec) + " " +
                        (audioPlayer?.windowStats(secs) ?: io.github.tunameatball.scrcpyrelay.audio.AudioPlayer.OFF_STATS))
                    lastLog = now; lastFrames = n; packets = 0; bytes = 0
                }
                val readCallNs = SystemClock.elapsedRealtimeNanos()
                val p = s.readPacket()
                val arrivedNs = SystemClock.elapsedRealtimeNanos()
                if (!running) break
                // 멈춤: 도착 간격이 길면, 같은 사이의 pts 간격으로 서버(src)·망(net)을 가른다.
                val frameNow = p is VideoPacket.Frame && !p.config
                // 키프레임: 헤더 플래그 또는 키 NAL(Redroid 인코더는 플래그를 세우지 않는다). 한 번만 본다.
                val idr = frameNow && s.video.hasKey(p.data)
                val keyFrame = frameNow && (p.keyFrame || idr)
                // 손실 멈춤이 이 패킷(키)으로 풀렸는지 — 패킷마다 거둬 지난 것이 남지 않게(Stall kind=loss).
                val lossFreeze = (s.link as? io.github.tunameatball.scrcpyrelay.relay.RelayLink)?.takeLossFreezeEnded() == true
                if (lastPacketNs > 0) {
                    val gapMs = (arrivedNs - lastPacketNs) / 1_000_000
                    if (gapMs >= NET_GAP_MARK_MS) rec.markNetGap(lastPacketNs, arrivedNs)
                    if (gapMs >= NET_GAP_STALL_MS) {
                        val ptsGapMs = if (frameNow && lastPtsUs >= 0) (p.ptsUs - lastPtsUs) / 1_000 else null
                        rec.stall(io.github.tunameatball.scrcpyrelay.stats.StallKind.classify(gapMs, ptsGapMs, lossFreeze), gapMs, ptsGapMs, m.stallKeyFields(lastPacketNs, keyFrame) +
                            " app_busy_ms=${io.github.tunameatball.scrcpyrelay.stats.StallKind.appBusyMs(lastPacketNs, readCallNs)}")
                    }
                }
                lastPacketNs = arrivedNs
                if (frameNow) { lastPtsUs = p.ptsUs; sync.onVideoPacket(p.ptsUs, arrivedNs / 1000) }
                if (p is VideoPacket.Session) lastPtsUs = -1
                if (p is VideoPacket.Frame) rec.packetHistory.add(arrivedNs, p.data.size)
                when (p) {
                    is VideoPacket.Session -> {
                        if (metaNs == 0L) metaNs = System.nanoTime()
                        frameStats.reset()
                        m.resetTimeline()
                        AppLog.i("Session", "meta size=${p.width}x${p.height} codec=${s.video.label} fps_setting=$maxFps scid=shared viewers=${s.viewers} relay_id=$relayId")
                        host.onVideoSize(p.width, p.height)
                        saveVideoSize(p.width, p.height)
                        dec.onSession(p)
                    }
                    is VideoPacket.Frame -> {
                        val nowNs = System.nanoTime()
                        if (firstPktNs == 0L) firstPktNs = nowNs
                        if (cfgNs == 0L && (p.config || s.video.hasSps(p.data))) cfgNs = nowNs
                        if (idrNs == 0L && idr) idrNs = nowNs
                        if (!p.config) {
                            frameStats.onPacket(p.ptsUs, arrivedNs, p.data.size, idr)
                            m.onPacket(p.ptsUs, arrivedNs, p.data.size, keyFrame, p.keyFrame)
                            lag.onFrame(p.ptsUs, arrivedNs / 1_000_000)?.let { ms ->
                                val v = (s.link as? io.github.tunameatball.scrcpyrelay.relay.RelayLink)?.lagCause()
                                host.onNotice(if (v?.net == true) Notice.LAG_NET else Notice.LAG, extra = " lag_ms=${ms.toLong()} transport=${s.transport.label} ${v?.fields()}")
                            }
                        }
                        dec.onFrame(p)
                        packets++; bytes += p.data.size
                        statBytes += p.data.size + 12
                        if (!shown && dec.framesRendered > 0) {
                            shown = true; attempt = 0; host.showStatus(null)
                            rec.firstFrameAtMs = SystemClock.elapsedRealtime()
                            LogSync.onConnected()
                            everConnected = true
                            host.onFirstFrame()
                            val now = AfterReconnect.Seen(maxFps, own.nowKbps, own.h265)
                            AfterReconnect.pick(why, seen, now)?.let { host.onNotice(it, arg = now.codec) }
                            seen = now
                            why = AfterReconnect.Why.OURS
                            AppLog.i("Session", "opts transport=${trail()} relay=${relayAddr().let { "${it.first}:${it.second}" }} enc_opts=${opts.encOptions.ifEmpty { "-" }} enc_fallback=$encOptsFailed " +
                                "dec_opts=${dec.decOpts ?: "-"} render=${if (opts.renderLatest) "latest" else "immediate"} sps_patch=${dec.spsPatchState} " +
                                "decoder=${dec.name} audio_codec=${if (s.audio != null) audioCodec else "-"}")
                            AppLog.i("Session", "first_frame after_header_ms=${(System.nanoTime() - t0) / 1_000_000} decoder=${dec.name} ll=${dec.lowLatency}")
                            // [연결] 을 누른 때부터 첫 화면까지(첫 세션만).
                            if (connectT0 > 0) {
                                AppLog.i("Connect", "done total_ms=${SystemClock.elapsedRealtime() - connectT0} transport=${trail()} reach_ms=$connectReachMs " +
                                    "server_ms=$serverMs first_frame_ms=${(System.nanoTime() - t0) / 1_000_000} result=ok")
                                connectT0 = 0L
                            }
                            // 단계별(헤더부터 ms): 세션 메타, SPS, IDR, 첫 디코더 출력, 이 줄(다음 패킷이 와야 본다), 폰 화면(Surface) 크기 바뀜.
                            fun ms(ns: Long) = if (ns == 0L) "-" else ((ns - t0) / 1_000_000).toString()
                            val surf = lastSurfaceChangeNs.takeIf { it > t0 }
                            AppLog.i("Session", "first_steps meta_ms=${ms(metaNs)} first_pkt_ms=${ms(firstPktNs)} sps_ms=${ms(cfgNs)} idr_ms=${ms(idrNs)} " +
                                "dec_out_ms=${ms(firstOutNs)} shown_ms=${ms(System.nanoTime())} surface_change_ms=${surf?.let { ms(it) } ?: "-"} " +
                                "audio=${if (s.audio != null) "on" else "off"} quick_reconnect=$quickReconnect transport=${s.transport.label} " +
                                "dec_ready_ms=${ms(dec.readyAtNs)} dec_start_ms=${dec.startMs.takeIf { it >= 0 } ?: "-"}")
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            if (e is io.github.tunameatball.scrcpyrelay.relay.RelayUnavailable && closeReason == null && !e.starting && fallBack(e.reason, e.relayDown, (System.nanoTime() - sessionStart) / 1_000_000)) {
                // 중계기에 못 붙었다: 서버는 open 이 정리했다. 기다리지 않고 다음 길로 다시 붙는다.
                closeReason = "중계기 없음(${e.reason})"
                transportSwitched = true
            } else if (closeReason != null) {
                // 우리가 닫아서 읽기가 끝났다(Surface 파괴·화면을 벗어남·프레임 수 변경·캡처 재시작). 오류가 아니다.
                AppLog.i("Session", "closed_by_us reason=${AppLog.q(closeReason)} read_end=normal raw=${e.javaClass.simpleName}")
            } else if (e is io.github.tunameatball.scrcpyrelay.relay.RelayUnavailable && e.relayDown) {
                // 중계기가 안 받는다(재시작·배포 중일 수 있다): 쌓인 스택 없이 한 줄, 다시 붙기는 ReconnectPolicy.RelayDown.
                relayDownSeen = true
                why = AfterReconnect.Why.LOST
                AppLog.w("Session", "relay_down reason=${AppLog.q(e.reason)} vpn_up=${if (io.github.tunameatball.scrcpyrelay.vpn.WireGuard.vpnUp(a)) 1 else 0}")
                lastError = Errors.describe(a, e)
                closeReason = "중계기 응답 없음(${e.reason})"
            } else if (e is VideoDecoder.H265Failed) {
                // 이 기기는 H.265 를 받겠다고 했지만 풀지 못했다: 기다리지 않고 H.264 만 받겠다고 다시 붙는다.
                io.github.tunameatball.scrcpyrelay.VideoCaps.h265Failed = true
                AppLog.w("Video", "h265_failed next=h264 err=${AppLog.q(e.cause.toString().take(160))}")
                closeReason = "H.265 디코더 실패"
                why = AfterReconnect.Why.LOST
                changingText = a.getString(R.string.session_reconnecting)
                settingChanged = true
            } else {
                errorSeen = true
                why = if ((opened?.link as? io.github.tunameatball.scrcpyrelay.relay.RelayLink)?.settingsChanged == true) AfterReconnect.Why.SHARED else AfterReconnect.Why.LOST
                // 조작 연결이 먼저 끊겨 길 전체가 닫혔으면 그 까닭을 붙인다: 영상 쪽 예외는 "udp closed" 같은 결과일 뿐이다.
                val ctlBy = (opened?.link as? io.github.tunameatball.scrcpyrelay.relay.RelayLink)?.ctlClosedBy
                AppLog.e("Session", "error", e, " relay_id=$relayId" + (ctlBy?.let { " cause=ctl_closed ctl_by=$it" } ?: ""))
                lastError = Errors.describe(a, e)
                errorCause = e.javaClass.simpleName
                closeReason = "예외: ${e.javaClass.simpleName}: ${e.message?.take(120)}"
            }
        } finally {
            watch?.cancel()
            framesInSession = decoder?.framesRendered ?: 0L
            decoder?.shutdown()
            audioPlayer?.close()
            stuck = stuckSeen
            opened?.let { linkTotals = it.link.totals() }
            closeAll()
        }
        val lengthMs = (System.nanoTime() - sessionStart) / 1_000_000
        // 멈춘 채 끝났다: 다음 패킷이 오지 않아 연결 고리가 세지 못한 멈춤을 여기서 한 번 센다(요약의 stall_* 에 든다).
        if (openedAtNs > 0) {
            val lastMs = (if (lastPacketNs > 0) lastPacketNs else openedAtNs) / 1_000_000
            io.github.tunameatball.scrcpyrelay.stats.StallWatch.openAtEnd(lastMs, SystemClock.elapsedRealtimeNanos() / 1_000_000, NET_GAP_STALL_MS)?.let { gap ->
                rec.openAtEnd(gap, closeReason ?: "-", "packets=${if (lastPacketNs > 0) 1 else 0} frames=$framesInSession link=${trail()}")
            }
        }
        AppLog.i("Session", "end reason=${AppLog.q(closeReason ?: "알 수 없음")} length_ms=$lengthMs frames=$framesInSession " +
            "quick_streak=${prev.quickFails + if (lengthMs < ReconnectPolicy.QUICK_SESSION_MS) 1 else 0} relay_id=$relayId")
        rec.logSummary(lengthMs, framesInSession, "transport=${trail()} " + m.summaryFields() + " " + linkTotals,
            audioPlayer?.summary() ?: io.github.tunameatball.scrcpyrelay.audio.AudioPlayer.OFF_SUMMARY)
        audioPlayer = null
        // 첫 화면 없이 끝난 세션(중계기는 답했다): 다음 성공까지 폰에 머물던 로그를 지금 올린다(이 화면에서 한 번).
        if (framesInSession == 0L && headerOk && !everConnected && !noFramesSynced && running && !disconnectRequested) {
            noFramesSynced = true
            LogSync.requestSync("no_frames")
        }
        // 인코더 옵션을 넣은 세션이 첫 화면도 못 내고 끝났다: 옵션 탓일 수 있으니 이 화면에선 옵션 없이 다시 붙는다.
        if (opts.encOptions.isNotEmpty() && headerOk && framesInSession == 0L && running && !disconnectRequested && !settingChanged && !stuck) {
            encOptsFailed = true
            AppLog.w("Session", "enc_opts_fallback opts=${AppLog.q(opts.encOptions)} reason=no_frames close=${AppLog.q(closeReason ?: "-")}")
        }
        val (next, st) = ReconnectPolicy.decide(prev.copy(attempt = attempt), lengthMs, disconnectRequested, running, transportSwitched, settingChanged, stuck,
            relayDown = relayDownSeen, cause = errorCause)
        when (next) {
            ReconnectPolicy.Next.UserDisconnect -> {
                // 사용자가 끊었다: 끝 줄까지 담아 올린다(대기 화면이 올리기 끝을 기다린다).
                if (everConnected) LogSync.requestSync("disconnect")
                endLogged = true
                endLoggedAt = SystemClock.elapsedRealtime()
            }
            ReconnectPolicy.Next.Stopped -> {}
            ReconnectPolicy.Next.TransportSwitched -> host.showStatus(a.getString(R.string.session_reconnecting))
            ReconnectPolicy.Next.SettingChanged -> {
                // 사용자가 fps 를 바꿨다. 기다리지 않고, 짧은 세션으로 세지 않고 다시 붙는다.
                settingChanged = false
                host.showStatus(changingText ?: a.getString(R.string.fps_changing))
            }
            is ReconnectPolicy.Next.GiveUp -> {
                AppLog.w("Session", "reconnect_stopped quick_streak=${next.quickFails} last_reason=${AppLog.q(closeReason)}")
                host.onGiveUp(a.getString(R.string.session_gave_up, lastError ?: a.getString(R.string.session_retry_later)))
            }
            is ReconnectPolicy.Next.CaptureReset -> {
                // 끊김이 아니라 화면 변화다. 처음엔 기다리지 않고 바로 다시 붙는다(고리가 되면 backoff).
                AppLog.i("Session", "reconnect reason=capture_reset backoff_ms=${next.backoffMs}")
                host.showStatus(a.getString(R.string.session_reloading))
            }
            // 일반 끊김 뒤 다시 붙기: 몇 번째·몇 ms 뒤·짧은 세션 연속.
            is ReconnectPolicy.Next.Retry -> AppLog.i("Session", "reconnect reason=${if (errorSeen) "error" else "ended"} attempt=${next.attempt} " +
                "sleep_ms=${next.sleepMs} quick_streak=${st.quickFails} same_cause_n=${st.sameCause} relay_id=$relayId")
            is ReconnectPolicy.Next.RelayDown -> {
                if (next.tries == 1 || next.tries % 10 == 0) AppLog.i("Session", "reconnect reason=relay_down tries=${next.tries} every_ms=${next.sleepMs}")
                host.showStatus(a.getString(R.string.relay_down_retrying))
            }
        }
        return next to st
    }

    /**
     * 멈춤 감시: 1초마다 마지막 패킷 뒤 시간을 보고 2·5·10초, 그 뒤 30초마다 `Stall open` 한 줄. 연결 고리는 다음 패킷을 기다리며
     * 막혀 있어 멈춘 동안 줄을 쓰지 못한다. 읽기 고리를 막지 않는다(따로 도는 코루틴, 줄 쓰기는 AppLog 스레드).
     */
    private fun startStallWatch(s: ScrcpySession, openedAtNs: Long): Job = scope.launch(CoroutineName("stall-watch")) {
        val w = io.github.tunameatball.scrcpyrelay.stats.StallWatch()
        val relay = s.link as? io.github.tunameatball.scrcpyrelay.relay.RelayLink
        while (true) {
            delay(1_000)
            relay?.watchTick()
            val last = lastPacketNs.takeIf { it > 0 } ?: openedAtNs
            val gap = w.tick(last / 1_000_000, SystemClock.elapsedRealtimeNanos() / 1_000_000) ?: continue
            if (disconnectRequested || session !== s) continue
            val d = currentDecoder
            AppLog.i("Stall", "open gap_ms=$gap ${relay?.watchFields() ?: "since_pong_ms=- udp_pkts_1s=- ctl_alive=-"} " +
                "dec_since_out_ms=${d?.msSinceLastOutput() ?: "-"} dec_in_queue=${d?.inQueueNow() ?: "-"} packets=${if (lastPacketNs > 0) 1 else 0} " +
                "link=${s.transport.label} ${io.github.tunameatball.scrcpyrelay.log.DeviceMonitor.brief} relay_id=$relayId")
        }
    }

    /**
     * 다시 연결 전에 서버에 닿는지 본다(연결 화면과 같은 [io.github.tunameatball.scrcpyrelay.vpn.VpnPath.ensure]). 안 닿고 VPN 자동 켜기가 켜져 있으면
     * 내장 터널을 켜고 기다린다. 닿았고 VPN 이 막 올라왔으면 길을 데운다.
     */
    private fun ensureReachable() {
        val r = io.github.tunameatball.scrcpyrelay.vpn.VpnPath.ensure(a, serverHost, port, WgPath.Request("reconnect", WgPath.Purpose.VIEW,
            cancelled = { !running },
            onStage = { stage ->
                when (stage) {
                    WgPath.Stage.TURNING_ON -> host.showStatus(a.getString(R.string.wg_turning_on))
                    WgPath.Stage.WARMING -> host.showStatus(a.getString(R.string.connect_warming))
                }
            }))
        if (r.warm?.ran == true) host.showStatus(a.getString(R.string.session_reconnecting), lastError)
    }

    /** 지난 세션의 영상 크기(디코더 미리 만들기). 처음이면 1536×720(흔한 Redroid 가로 설정 값). */
    private fun lastVideoSize(): Pair<Int, Int> = a.getSharedPreferences("main", android.content.Context.MODE_PRIVATE).let {
        it.getInt(KEY_VIDEO_W, 1536) to it.getInt(KEY_VIDEO_H, 720)
    }

    private fun saveVideoSize(w: Int, h: Int) {
        if (lastVideoSize() == (w to h)) return
        a.getSharedPreferences("main", android.content.Context.MODE_PRIVATE).edit().putInt(KEY_VIDEO_W, w).putInt(KEY_VIDEO_H, h).apply()
    }

    /** 지난 연결의 코덱(디코더 미리 만들기). 처음이거나 H.265 가 실패했으면 H.264. */
    private fun lastVideoCodec(): VideoCodec =
        VideoCodec.of(a.getSharedPreferences("main", android.content.Context.MODE_PRIVATE).getInt(KEY_VIDEO_CODEC, 0))
            ?.takeIf { it.bit and io.github.tunameatball.scrcpyrelay.VideoCaps.bits(a) != 0 } ?: VideoCodec.H264

    private fun saveVideoCodec(v: VideoCodec) =
        a.getSharedPreferences("main", android.content.Context.MODE_PRIVATE).edit().putInt(KEY_VIDEO_CODEC, v.id).apply()

    private fun audioProperty(key: String): Int? =
        runCatching { a.getSystemService(android.media.AudioManager::class.java).getProperty(key)?.toIntOrNull() }.getOrNull()

    /** Stats 줄 뒷부분: 중계기 왕복(rtt_ms), 입력, 디코더 줄, 이 앱 uid 의 트래픽. */
    private fun extraStats(d: VideoDecoder): String {
        val rtt = LogSync.rtt.drain()
        val input = inputStats.drain()
        val (inQ, late, skip) = d.drainStats()
        val uid = android.os.Process.myUid()
        val rx = android.net.TrafficStats.getUidRxBytes(uid)
        val tx = android.net.TrafficStats.getUidTxBytes(uid)
        val rxD = if (lastUidRx >= 0 && rx >= 0) rx - lastUidRx else -1
        val txD = if (lastUidTx >= 0 && tx >= 0) tx - lastUidTx else -1
        lastUidRx = rx; lastUidTx = tx
        return "rtt_ms=${rtt?.first ?: "-"} rtt_max_ms=${rtt?.second ?: "-"} rtt_n=${rtt?.third ?: 0} " +
            "touch_n=${input.touch} key_n=${input.key} ctl_write_max_ms=${input.writeMaxMs} ctl_backlog_max=${input.backlogMax} " +
            "in_queue_max=$inQ late_drop_n=$late render_skip_n=$skip uid_rx_bytes=${if (rxD >= 0) rxD else "-"} uid_tx_bytes=${if (txD >= 0) txD else "-"} resync_n=${d.takeResyncN()}"
    }

    companion object {
        /** `adb logcat -s RV.RedroidStats` 로 5초마다 진단을 뽑는다. */
        const val STATS_TAG = "RV.RedroidStats"
        /** 이 이상 영상 패킷이 안 오면 Stall. kind 는 pts 간격으로 net·src 를 가른다(StallKind). */
        const val NET_GAP_STALL_MS = 250L
        /** 이 이상 빈 패킷 간격은 render 멈춤에서 뺄 몫으로 기억한다. */
        const val NET_GAP_MARK_MS = 50L
        private const val KEY_VIDEO_W = "last_video_w"
        private const val KEY_VIDEO_H = "last_video_h"
        private const val KEY_VIDEO_CODEC = "video_codec"
    }
}
