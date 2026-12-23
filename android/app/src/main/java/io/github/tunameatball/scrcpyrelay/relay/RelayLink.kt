package io.github.tunameatball.scrcpyrelay.relay

import io.github.tunameatball.scrcpyrelay.quietly
import android.os.Process
import io.github.tunameatball.scrcpyrelay.scrcpy.AudioIn
import io.github.tunameatball.scrcpyrelay.scrcpy.MediaLink
import io.github.tunameatball.scrcpyrelay.scrcpy.PacketIn
import io.github.tunameatball.scrcpyrelay.scrcpy.StreamIn
import io.github.tunameatball.scrcpyrelay.scrcpy.Transport
import io.github.tunameatball.scrcpyrelay.scrcpy.VideoPacket
import okio.Buffer
import okio.buffer
import okio.source
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 중계기 경유(tcp-relay, udp). 세션 설정·메타·조작·알림은 두 방식이 같은 조작 연결([RelayControl])을 쓰고, 영상·소리 전송만 다르다
 * (protocol/PROTOCOL.md). 중계기에 못 붙으면 [RelayUnavailable] — 부르는 쪽이 다음 방식으로 내려간다.
 */
class RelayLink private constructor(
    private val ctl: RelayControl,
    override val transport: Transport,
    override val video: PacketIn,
    override val audio: AudioIn?,
    private val udp: UdpReceiver?,
    private val sockets: List<Socket>,
) : MediaLink {
    override val deviceName: String get() = ctl.ok.name
    /** 중계기 OK(attach 면 공유 서버 설정·시청자 수가 있다). */
    val ok: RelayProtocol.Ok get() = ctl.ok

    init {
        // 중계기가 죽거나 조작 연결이 끊기면 길 전체를 닫는다: UDP 는 "닫힘" 이 없어 영상 읽기가 끝없이 기다렸다(중계기 재시작 시험).
        ctl.onClosed = { close() }
        udp?.onLoss = { pts -> requestResync(RelayProtocol.RESYNC_UDP_LOSS, "udp_loss", pts) }
        ctl.transportLabel = transport.label
    }

    /** 중계기 세션 id(16진 8자리). 중계기 `session start id=` 와 같은 값이라 두 로그를 맞추는 키다. */
    val relayId: String get() = "%08x".format(ctl.ok.session)

    /**
     * 다시 맞추기를 보냈을 때(목표 pts, 까닭): 디코더가 따라잡는 동안 그리지 않는다. 중계기가 RESYNC 를 모르면(옛 중계기) 보내지 않고
     * 부르지도 않는다 — 지금처럼 다음 키를 기다린다.
     */
    @Volatile var onResync: ((targetPtsUs: Long, why: String) -> Unit)? = null
    @Volatile private var lastResyncAt = 0L

    /** 다시 맞추기 요청(500ms 에 한 번까지). 보냈으면 true. */
    fun requestResync(why: Int, whyName: String, targetPtsUs: Long): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastResyncAt < RESYNC_MIN_GAP_MS) return false
        val sent = runCatching { ctl.sendResync(why) }.getOrDefault(false)
        if (!sent) return false
        lastResyncAt = now
        onResync?.invoke(targetPtsUs, whyName)
        return true
    }

    /** 조작 연결이 우리 밖의 까닭으로 닫혔으면 그 까닭(read|ping_write|err), 아니면 null. */
    val ctlClosedBy: String? get() = ctl.closedBy?.takeIf { it != RelayControl.BY_LOCAL }

    /** 중계기가 설정을 바꾸느라(다른 기기가 바꿨거나 코덱이 달라져서) 이 연결을 닫았다. */
    val settingsChanged: Boolean get() = ctl.closeReason == "settings_changed"

    /** 영상이 늦을 때 네트워크 탓인지(TCP 는 모른다). */
    fun lagCause(): io.github.tunameatball.scrcpyrelay.notice.NetEvidence.Verdict =
        udp?.net?.judge(android.os.SystemClock.elapsedRealtime()) ?: io.github.tunameatball.scrcpyrelay.notice.NetEvidence.Verdict(io.github.tunameatball.scrcpyrelay.notice.NetEvidence.UNKNOWN)

    /** 지난 1초에 받은 UDP 패킷 수(멈춤 감시가 1초마다 [watchTick] 으로 잰다, tcp-relay 는 -1). */
    @Volatile private var udp1s = -1L

    /** 멈춤 감시가 1초마다 부른다(감시 스레드 하나). 할당 없음. */
    fun watchTick() { udp?.let { udp1s = it.packetsSinceLastAsk() } }

    /** 멈춤 감시 줄(Stall open)에 붙일 칸: 마지막 PONG 뒤 ms, 지난 1초 받은 UDP 패킷 수, 조작 연결이 살아 있나. */
    fun watchFields(): String = "since_pong_ms=${ctl.sincePongMs()} udp_pkts_1s=${if (udp1s >= 0) udp1s.toString() else "-"} " +
        "ctl_alive=${if (ctl.alive) 1 else 0}"

    override fun sendControl(b: Buffer) = ctl.sendCtrl(b.readByteArray())
    override fun startControlDrain() {} // RelayControl 의 읽기 스레드가 기기 메시지를 읽어 버린다

    override fun windowStats(): String = (udp?.windowStats() ?: emptyUdp()) + " " + ctl.relayStats()
    override fun totals(): String = (udp?.totals() ?: emptyUdp()) + " " + ctl.relayStats()

    /** UDP 길에서 손실 멈춤이 막 풀렸는지(영상 읽기 고리가 패킷마다 거둔다). TCP 는 늘 false. */
    fun takeLossFreezeEnded(): Boolean = udp?.takeLossFreezeEnded() ?: false

    private fun emptyUdp() = (io.github.tunameatball.scrcpyrelay.relay.FrameAssembler.FIELDS + listOf("aud_udp_lost_n", "aud_udp_recovered_n", "aud_udp_lost_whole_n", "aud_udp_lost_partial_n",
        "udp_rtt_ms", "udp_rtt_max_ms", "udp_rtt_n")).joinToString(" ") { "$it=-" }

    override fun close() {
        udp?.close()
        sockets.forEach { quietly { it.close() } }
        ctl.close()
    }

    companion object {
        /** 다시 맞추기 요청 사이 최소 간격(중계기도 300ms 안 요청은 busy 로 버린다). */
        const val RESYNC_MIN_GAP_MS = 500L
        /** attach(영상·소리) 소켓 연결 시간 초과. HELLO→OK 는 [RelayControl.handshake] 의 12초. */
        private const val CONNECT_TIMEOUT_MS = 3_000
        /** UDP 첫 패킷을 이만큼 못 받으면 tcp-relay 로 내려간다. */
        const val UDP_FIRST_PACKET_MS = 3_000L

        /** 중계기에 붙어 공유 서버에 attach 한다. 중계기에 닿지 않으면 relayDown 인 [RelayUnavailable]. */
        fun open(host: String, port: Int, transport: Transport, prefix: Int, audio: Boolean, want: RelayProtocol.Shared, apply: Boolean,
                 settings: RelayProtocol.Settings?,
                 steps: io.github.tunameatball.scrcpyrelay.scrcpy.StepLog, ms: () -> Long): RelayLink {
            val udpMode = transport == Transport.UDP
            val sock = RelayControl.dial(host, port)
            steps.step("중계기 연결 ${ms()}ms", "relay_dial")
            val ctl = RelayControl.handshake(sock, RelayProtocol.helloAttach(prefix, audio, udpMode, want, apply, resync = true, settings = settings))
            steps.step("중계기 OK transport=${transport.label} session=${"%08x".format(ctl.ok.session)} ${ms()}ms", "relay_hello")
            try {
                if (!udpMode) {
                    val v = attach(host, port, ctl.ok, 0)
                    val a = if (audio) attach(host, port, ctl.ok, 1) else null
                    steps.step("중계기 영상${if (a != null) "·소리" else ""} 연결 ${ms()}ms", "relay_attach")
                    return RelayLink(ctl, transport, StreamIn(v.getInputStream().source().buffer()).let { s -> PacketIn { s.read() } },
                        a?.let { StreamIn(it.getInputStream().source().buffer()) }, null, listOfNotNull(v, a))
                }
                val rx = UdpReceiver(InetSocketAddress(host, ctl.ok.udpPort), ctl.ok.session, ctl.ok.token, audio,
                    io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec.of(ctl.ok.videoCodec) ?: io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec.H264)
                if (!rx.awaitFirst(UDP_FIRST_PACKET_MS)) {
                    rx.close()
                    throw RelayUnavailable("udp_no_packets_${UDP_FIRST_PACKET_MS}ms")
                }
                steps.step("UDP 첫 패킷 ${ms()}ms", "udp_first")
                return RelayLink(ctl, transport, rx.videoIn, rx.audioIn, rx, emptyList())
            } catch (e: Throwable) {
                ctl.close()
                throw if (e is RelayUnavailable) e else RelayUnavailable("attach_${e.javaClass.simpleName}", e)
            }
        }

        private fun attach(host: String, port: Int, ok: RelayProtocol.Ok, stream: Int): Socket {
            val s = Socket()
            s.tcpNoDelay = true
            s.receiveBufferSize = 1 shl 20
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
            RelayProtocol.writeFrame(out, RelayProtocol.T_ATTACH, RelayProtocol.attach(ok.session, ok.token, stream))
            return s
        }
    }
}

/** 중계기 조작 연결: HELLO·OK, 조작 바이트(CTRL), 1초 PING, 중계기 STATS. */
class RelayControl private constructor(private val sock: Socket, val ok: RelayProtocol.Ok,
    private val out: DataOutputStream, private val input: DataInputStream) {
    // HELLO·OK 를 읽은 그 스트림을 그대로 쓴다: OK 바로 뒤 틀(IME_STATE)을 다른 버퍼가 삼키지 않게.
    @Volatile private var closed = false
    @Volatile private var lastStats: String? = null
    /** 닫은 쪽: read(읽기 끊김·EOF)·ping_write(PING 쓰기 실패)·err(중계기 ERR)·local(우리가 닫음). 닫히기 전엔 null. */
    @Volatile var closedBy: String? = null
        private set
    /** 로그의 transport= (RelayLink 가 정한다). */
    @Volatile var transportLabel: String = "-"
    private val openedAt = android.os.SystemClock.elapsedRealtime()
    @Volatile private var lastPongAt = 0L
    @Volatile private var lastRttMs = -1L
    val alive: Boolean get() = !closed

    /** 마지막 PONG 뒤 ms(아직 없으면 붙은 뒤 ms). */
    fun sincePongMs(): Long = sincePongMs(android.os.SystemClock.elapsedRealtime())
    @Volatile var closeReason: String? = null
        private set
    /** 닫힐 때 한 번(중계기 끊김 포함). */
    @Volatile var onClosed: (() -> Unit)? = null

    private fun start() {
        Thread({
            try {
                while (!closed) {
                    val (type, p) = RelayProtocol.readFrame(input)
                    when (type) {
                        RelayProtocol.T_STATS -> lastStats = String(p, Charsets.UTF_8)
                        // Redroid 화면 키보드 상태: 붙을 때 한 번, 누가 바꾸면 모두에게.
                        RelayProtocol.T_IME_STATE -> ImeRemote.parse(String(p, Charsets.UTF_8))?.let { ImeRemote.received(this, it) }
                        RelayProtocol.T_IME_INFO -> ImeRemote.info(this, String(p, Charsets.UTF_8))
                        RelayProtocol.T_ERR -> { closeReason = String(p, Charsets.UTF_8); io.github.tunameatball.scrcpyrelay.log.AppLog.w("Relay", "err reason=${io.github.tunameatball.scrcpyrelay.log.AppLog.q(closeReason)}"); close(BY_ERR, null) }
                        // PONG: 보낸 시각을 그대로 돌려받아 왕복을 잰다(Stats 의 rtt_ms).
                        RelayProtocol.T_PONG -> if (p.size >= 8) {
                            lastPongAt = android.os.SystemClock.elapsedRealtime()
                            val rtt = System.currentTimeMillis() - java.nio.ByteBuffer.wrap(p).long
                            if (rtt in 0..60_000) { io.github.tunameatball.scrcpyrelay.log.LogSync.rtt.add(rtt); lastRttMs = rtt }
                        }
                        else -> {} // CTRL(기기 메시지)은 버린다
                    }
                }
            } catch (e: IOException) {
                close(BY_READ, e)
            }
        }, "relay-ctl-in").apply { isDaemon = true; start() }
        Thread({
            while (!closed) {
                runCatching { send(RelayProtocol.T_PING, java.nio.ByteBuffer.allocate(8).putLong(System.currentTimeMillis()).array()) }
                    .onFailure { close(BY_PING_WRITE, it) }
                Thread.sleep(1_000)
            }
        }, "relay-ping").apply { isDaemon = true; start() }
    }

    @Synchronized
    private fun send(type: Int, p: ByteArray) {
        if (closed) throw IOException("relay control closed")
        RelayProtocol.writeFrame(out, type, p)
    }

    fun sendCtrl(b: ByteArray) = send(RelayProtocol.T_CTRL, b)

    /** Redroid 화면 키보드 켜기·끄기. 일하는 스레드에서. */
    fun sendImeSet(on: Boolean) = send(RelayProtocol.T_IME_SET, byteArrayOf(if (on) 1 else 0))

    /** 다시 맞추기 요청. 중계기가 받지 않으면(features bit0 없음) 보내지 않고 false. */
    fun sendResync(why: Int): Boolean {
        if (!ok.resync) return false
        send(RelayProtocol.T_RESYNC, byteArrayOf(why.toByte()))
        return true
    }

    /** 원격 입력기 편집. 조작 연결 쓰기라 CTRL 과 차례가 섞이지 않는다. */
    fun sendImeEdit(p: ByteArray) = send(RelayProtocol.T_IME_EDIT, p)

    /** 중계기 STATS 의 칸(relay_mode·pkts·bytes 를 빼고 LINK_FIELDS 의 relay_* 만, 아직 없으면 `-`). */
    fun relayStats(): String {
        val kv = lastStats?.split(" ")?.mapNotNull { it.split("=", limit = 2).takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }?.toMap().orEmpty()
        return listOf("relay_age_max_ms", "relay_unsent_max", "relay_nack_n", "relay_resent_n", "relay_drop_n").joinToString(" ") { "$it=${kv[it] ?: "-"}" }
    }

    fun close() = close(BY_LOCAL, null)

    /**
     * 닫는다. 처음 닫는 쪽만 한 줄을 남긴다: `Relay ctl_closed by= err= msg= since_pong_ms= last_rtt_ms= age_ms= transport=`.
     * 읽기 끊김·PING 실패도 이 줄로 남는다(영상 쪽 `Session error … msg="udp closed"` 만으로는 까닭을 모른다).
     */
    private fun close(by: String, t: Throwable?) {
        synchronized(this) {
            if (closed) return
            closed = true
            closedBy = by
        }
        quietly { sock.close() }
        val now = android.os.SystemClock.elapsedRealtime()
        val msg = if (by == BY_ERR) closeReason else t?.message
        io.github.tunameatball.scrcpyrelay.log.AppLog.i("Relay", "ctl_closed by=$by err=${t?.javaClass?.simpleName ?: "-"} msg=${io.github.tunameatball.scrcpyrelay.log.AppLog.q(msg?.take(120))} " +
            "since_pong_ms=${sincePongMs(now)} last_rtt_ms=${if (lastRttMs >= 0) lastRttMs else "-"} age_ms=${now - openedAt} transport=$transportLabel " +
            "relay_id=${"%08x".format(ok.session)}")
        ImeRemote.detach(this)
        onClosed?.invoke()
    }

    private fun sincePongMs(now: Long): Long = now - (if (lastPongAt > 0) lastPongAt else openedAt)

    companion object {
        const val BY_READ = "read"
        const val BY_PING_WRITE = "ping_write"
        const val BY_ERR = "err"
        const val BY_LOCAL = "local"

        /** 중계기에 TCP 로 붙기만 한다. 안 되면 relayDown(다른 길이 없어 다시 시도한다). */
        fun dial(host: String, port: Int): Socket {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), 3_000)
                return s
            } catch (e: IOException) {
                quietly { s.close() }
                throw RelayUnavailable("connect_${e.javaClass.simpleName}", e, relayDown = true)
            }
        }

        /** 붙여 둔 연결로 HELLO([hello] 바이트) → OK. */
        fun handshake(s: Socket, hello: ByteArray): RelayControl {
            try {
                s.soTimeout = 12_000
                val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                RelayProtocol.writeFrame(out, RelayProtocol.T_HELLO, hello)
                val input = DataInputStream(BufferedInputStream(s.getInputStream()))
                val (type, p) = RelayProtocol.readFrame(input)
                if (type == RelayProtocol.T_ERR) throw RelayUnavailable("refused:" + String(p, Charsets.UTF_8).take(80))
                if (type != RelayProtocol.T_OK) throw RelayUnavailable("bad_reply_$type")
                s.soTimeout = 0
                return RelayControl(s, RelayProtocol.decodeOk(p), out, input).also { c ->
                    ImeRemote.attach(c, send = { on -> c.sendImeSet(on) }, sendEdit = { p -> c.sendImeEdit(p) })
                    c.start()
                }
            } catch (e: Throwable) {
                quietly { s.close() }
                throw if (e is RelayUnavailable) e else RelayUnavailable("hello_${e.javaClass.simpleName}", e)
            }
        }
    }
}

/**
 * UDP 받기 스레드 하나: 패킷을 [FrameAssembler]·[AudioAssembler] 에 넣고, 10ms 마다 NACK·버리기 판단, 1초마다 U_PING,
 * 첫 패킷 전에는 200ms 마다 U_HELLO. 영상·소리는 큐로 넘긴다(읽는 쪽은 기존 영상·소리 스레드).
 */
class UdpReceiver(private val relay: InetSocketAddress, private val session: Int, private val token: Int, audio: Boolean,
                  codec: io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec) {
    private val sock = DatagramSocket().apply { receiveBufferSize = 4 shl 20; soTimeout = 10 }
    @Volatile private var closed = false
    @Volatile private var firstAt = 0L
    private val videoQ = LinkedBlockingQueue<VideoPacket>(600)
    private val audioQ = LinkedBlockingQueue<VideoPacket>(400)
    /** 프레임을 버려 키를 기다리기 시작했다(받기 스레드). RelayLink 가 다시 맞추기를 요청한다. */
    @Volatile var onLoss: ((latestPtsUs: Long) -> Unit)? = null
    private val frames = FrameAssembler(
        sendNack = { f, b, s -> send(RelayProtocol.nack(session, f, b, s)) },
        emit = { p -> if (!videoQ.offer(p)) queueFull() },
        onLoss = { pts -> onLoss?.invoke(pts) },
        codec = codec,
    )
    private val sound = AudioAssembler { p -> audioQ.offer(p) }
    /** 영상 줄이 넘쳐 버린 패킷: 패킷마다 한 줄이던 것을 5초에 한 줄로, 버린 수는 n=(받기 스레드만). */
    @Volatile private var queueFullN = 0
    private var queueFullAt = Long.MIN_VALUE

    private fun queueFull() {
        queueFullN++
        val now = android.os.SystemClock.elapsedRealtime()
        if (queueFullAt != Long.MIN_VALUE && now - queueFullAt < 5_000) return
        io.github.tunameatball.scrcpyrelay.log.AppLog.w("Relay", "video_queue_full n=$queueFullN q=${videoQ.size}")
        queueFullAt = now
        queueFullN = 0
    }
    private var lostSeen = 0
    private var recSeen = 0
    /** 받은 UDP 패킷 수(받기 스레드만 늘린다). 멈춤 감시가 [packetsSinceLastAsk] 로 읽는다. */
    @Volatile private var pktTotal = 0L
    private var pktAsked = 0L
    /** 마지막으로 잰 왕복(다음 핑에 싣는다, 받기 스레드만). */
    private var rttT = 0L
    private var rttMs = 0L
    private val rtts = io.github.tunameatball.scrcpyrelay.stats.RttWindow()
    val net = io.github.tunameatball.scrcpyrelay.notice.NetEvidence()
    private var wholeSeen = 0
    private var partSeen = 0
    private val thread = Thread({ loop() }, "udp-recv").apply { isDaemon = true; start() }

    val videoIn = PacketIn { take(videoQ) }
    val audioIn: AudioIn? = if (!audio) null else object : AudioIn {
        override fun read(): VideoPacket = take(audioQ)
        override fun readCodec(): Int {
            while (!closed) { sound.codec?.let { return it }; Thread.sleep(5) }
            throw IOException("closed")
        }
        override fun drainForever() { while (!closed) { audioQ.clear(); Thread.sleep(100) } }
    }

    private fun take(q: LinkedBlockingQueue<VideoPacket>): VideoPacket {
        while (true) {
            q.poll(100, TimeUnit.MILLISECONDS)?.let { return it }
            if (closed) throw IOException("udp closed")
        }
    }

    private fun send(b: ByteArray) {
        quietly { sock.send(DatagramPacket(b, b.size, relay)) }
    }

    fun awaitFirst(ms: Long): Boolean {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline) {
            if (firstAt > 0) return true
            Thread.sleep(10)
        }
        return firstAt > 0
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val buf = ByteArray(2048)
        val pkt = DatagramPacket(buf, buf.size)
        var lastTick = 0L
        var lastHello = 0L
        var lastPing = 0L
        while (!closed) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (firstAt == 0L && now - lastHello >= 200) { lastHello = now; send(RelayProtocol.udpHello(session, token)) }
            if (now - lastPing >= 1_000) {
                lastPing = now
                send(RelayProtocol.udpPing(session, System.currentTimeMillis(), rttT, rttMs))
                net.onCount(frames.fecN(), frames.nackN(), pktTotal, now)
            }
            try {
                pkt.setLength(buf.size)
                sock.receive(pkt)
                val n = pkt.length
                pktTotal++
                if (n >= 8 && buf[0].toInt() == RelayProtocol.VERSION) {
                    if (firstAt == 0L) firstAt = now
                    when (buf[1].toInt() and 0xff) {
                        RelayProtocol.U_VIDEO -> frames.onPacket(buf, n, android.os.SystemClock.elapsedRealtime())
                        RelayProtocol.U_PONG -> if (n >= 16) {
                            val sent = java.nio.ByteBuffer.wrap(buf, 8, 8).long
                            val rtt = System.currentTimeMillis() - sent
                            if (rtt in 0..60_000) { rttT = sent; rttMs = rtt; rtts.add(rtt); net.onRtt(rtt, android.os.SystemClock.elapsedRealtime()) }
                        }
                        RelayProtocol.U_AUDIO -> quietly { sound.onPacket(RelayProtocol.Audio(buf, n)) }
                        RelayProtocol.U_AUDIO_PIECE -> quietly { sound.onPiece(RelayProtocol.AudioPiece(buf, n)) }
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (e: IOException) {
                if (!closed) io.github.tunameatball.scrcpyrelay.log.AppLog.caught("udp_recv", e)
            }
            val t = android.os.SystemClock.elapsedRealtime()
            if (t - lastTick >= 10) { lastTick = t; frames.tick(t) }
        }
    }

    fun windowStats(): String {
        val lost = sound.lost; val rec = sound.recovered
        val whole = sound.lostWhole; val part = sound.lostPartial
        val s = frames.window(android.os.SystemClock.elapsedRealtime()) + " aud_udp_lost_n=${lost - lostSeen} aud_udp_recovered_n=${rec - recSeen}" +
            " aud_udp_lost_whole_n=${whole - wholeSeen} aud_udp_lost_partial_n=${part - partSeen}" +
            (rtts.drain()?.let { (mid, max, n) -> " udp_rtt_ms=$mid udp_rtt_max_ms=$max udp_rtt_n=$n" } ?: " udp_rtt_ms=- udp_rtt_max_ms=- udp_rtt_n=0")
        lostSeen = lost; recSeen = rec; wholeSeen = whole; partSeen = part
        return s
    }

    /** 지난번 부른 뒤 받은 UDP 패킷 수(멈춤 감시 스레드 하나만 부른다). */
    /** 손실로 얼었던 것이 키로 풀렸는지(한 번 거두면 지운다, Stall kind=loss). */
    fun takeLossFreezeEnded(): Boolean = frames.takeLossFreezeEnded()
    fun packetsSinceLastAsk(): Long { val t = pktTotal; val d = t - pktAsked; pktAsked = t; return d }

    fun totals(): String = frames.totals() + " aud_udp_lost_n=${sound.lost} aud_udp_recovered_n=${sound.recovered}" +
        " aud_udp_lost_whole_n=${sound.lostWhole} aud_udp_lost_partial_n=${sound.lostPartial} udp_rtt_ms=- udp_rtt_max_ms=- udp_rtt_n=-"

    fun close() {
        closed = true
        quietly { sock.close() }
        // 5초 창 안에서 더 버리고 줄을 못 남긴 몫.
        if (queueFullN > 0) io.github.tunameatball.scrcpyrelay.log.AppLog.w("Relay", "video_queue_full n=$queueFullN q=${videoQ.size} at=close")
    }
}
