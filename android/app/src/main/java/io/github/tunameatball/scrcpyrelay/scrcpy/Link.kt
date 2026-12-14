package io.github.tunameatball.scrcpyrelay.scrcpy

import okio.Buffer
import okio.BufferedSource
import java.io.Closeable

/**
 * 연결 단계 한 줄(0.2.2): 기존 한국어 문장은 그대로 두고, 같은 줄에 `name= ms=(이 단계) at_ms=(처음부터)` 를 더한다.
 * 문장과 칸 사이는 [SEP] 로 넘기고, 받는 쪽(ViewerActivity)이 칸을 따옴표 밖에 붙인다.
 */
class StepLog(private val log: (String) -> Unit, private val now: () -> Long) {
    private var last = 0L
    fun step(msg: String, name: String) {
        val at = now()
        log("$msg$SEP name=$name ms=${at - last} at_ms=$at")
        last = at
    }

    companion object {
        const val SEP = '\u001F'
    }
}

/** 전송 방식(0.2.0). 로그의 transport= 값. */
enum class Transport(val label: String) {
    UDP("udp"), TCP_RELAY("tcp-relay");

    /** 이 방식이 안 될 때 내려갈 다음 방식. 0.6.0 부터 직접 연결(tcp-adb)이 없어 tcp-relay 가 끝이다. */
    fun fallback(): Transport? = when (this) { UDP -> TCP_RELAY; TCP_RELAY -> null }

    companion object {
        fun of(label: String?): Transport? = entries.firstOrNull { it.label == label }
    }
}

/** 영상 패킷을 하나씩 내는 쪽(막히며 기다린다, 끝나면 IOException). */
fun interface PacketIn {
    fun read(): VideoPacket
}

/** 소리: 첫 u32(코덱 또는 꺼짐 표시)와 그 뒤 패킷들. */
interface AudioIn : PacketIn {
    fun readCodec(): Int
    /** 끈 뒤에도 서버가 보내는 것을 읽어 버린다(서버 쪽 쓰기가 막히지 않게). 닫힐 때까지 돈다. */
    fun drainForever()
}

/** 바이트 스트림(중계기 TCP)에서 scrcpy 패킷을 읽는다. tcp-adb 와 tcp-relay 가 같이 쓴다. */
class StreamIn(private val src: BufferedSource) : AudioIn {
    override fun read(): VideoPacket = VideoPacket.read(src)
    override fun readCodec(): Int = src.readInt()
    override fun drainForever() { while (true) src.skip(src.buffer.size.coerceAtLeast(1)) }
}

/**
 * 영상·소리·조작이 오가는 길 하나: tcp-relay·udp(io.github.tunameatball.scrcpyrelay.relay.RelayLink). 0.6.0 부터 서버는 중계기가 띄우고 나눠 보낸다(protocol/PROTOCOL.md "공유 서버").
 */
interface MediaLink : Closeable {
    val transport: Transport
    val deviceName: String
    val video: PacketIn
    /** 소리를 켜고 연 세션이면. */
    val audio: AudioIn?
    /** 조작 메시지 바이트를 보낸다(묶인 한 메시지씩). */
    fun sendControl(b: Buffer)
    /** 기기 메시지(클립보드 등)를 읽어 버리는 일을 시작한다. */
    fun startControlDrain()
    /** Stats 줄에 붙일 전송 칸(5초 창, 부르면 비운다). 칸 차례는 [LINK_FIELDS]. */
    fun windowStats(): String
    /** Session summary 에 붙일 누계. */
    fun totals(): String

    companion object {
        /** 모든 방식이 같은 칸을 낸다(없는 값은 `-`): UDP 받기 + 중계기 STATS. */
        val LINK_FIELDS = io.github.tunameatball.scrcpyrelay.relay.FrameAssembler.FIELDS + listOf("aud_udp_lost_n", "aud_udp_recovered_n", "aud_udp_lost_whole_n", "aud_udp_lost_partial_n",
            "relay_age_max_ms", "relay_unsent_max", "relay_nack_n", "relay_resent_n", "relay_drop_n")
        val EMPTY_STATS = LINK_FIELDS.joinToString(" ") { "$it=-" }
    }
}
