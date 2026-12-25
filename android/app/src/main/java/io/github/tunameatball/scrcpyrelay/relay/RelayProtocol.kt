package io.github.tunameatball.scrcpyrelay.relay

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/** protocol/PROTOCOL.md 의 바이트 꼴(앱 쪽). 중계기 relay/internal/proto/proto.go 와 같아야 한다 — RelayProtocolTest 가 protocol/vectors.json 으로 본다. */
object RelayProtocol {
    const val VERSION = 1
    const val PORT = 27200

    const val T_HELLO = 0x01
    const val T_OK = 0x02
    const val T_ERR = 0x03
    const val T_ATTACH = 0x04
    const val T_HEALTH = 0x05
    const val T_HEALTH_OK = 0x06
    const val T_CTRL = 0x10
    const val T_PING = 0x11
    const val T_PONG = 0x12
    const val T_STATS = 0x13
    /** Redroid 화면 키보드: IME_SET 1바이트(0 끔·1 켬), IME_STATE 한 줄([ImeRemote.parse]). */
    const val T_IME_SET = 0x16
    const val T_IME_STATE = 0x17
    /** 원격 입력기: IME_EDIT 편집 op([ImeEdit]), IME_INFO 한 줄(`ime=up|down`). */
    const val T_IME_EDIT = 0x1D
    const val T_IME_INFO = 0x1E
    /** 다시 맞추기: 시청자→중계기, payload why u8([RESYNC_UDP_LOSS]…). 중계기가 OK features bit0 을 세웠을 때만 보낸다. */
    const val T_RESYNC = 0x1F
    const val RESYNC_OTHER = 0
    const val RESYNC_UDP_LOSS = 1
    const val RESYNC_DECODER = 2
    const val RESYNC_REATTACH = 3
    /** attach OK features bit0: 중계기가 RESYNC 를 받는다. */
    const val OK_FEATURE_RESYNC = 1

    const val U_HELLO = 0x20
    const val U_VIDEO = 0x21
    const val U_AUDIO = 0x22
    const val U_NACK = 0x23
    const val U_PING = 0x24
    const val U_PONG = 0x25
    const val U_HELLO_ACK = 0x26
    /** 큰 소리 프레임(raw PCM)의 조각 + RS 패리티. 압축 소리(FLAC·Opus)는 그대로 [U_AUDIO]. */
    const val U_AUDIO_PIECE = 0x27

    const val FLAG_KEY = 1
    const val FLAG_CONFIG = 2
    const val FLAG_RESENT = 4

    const val VIDEO_HEADER = 32
    const val AUDIO_HEADER = 36
    const val AUDIO_PIECE_HEADER = 32
    /** scrcpy 소리 코덱 id "raw"(소리 스트림 첫 u32). */
    const val CODEC_RAW = 0x00726177
    /** 블록 하나의 데이터 바이트(1200 × 200). */
    const val BLOCK_BYTES = 1200 * 200
    const val MAX_FRAME = 1 shl 20

    /**
     * attach 설정: fps 30·60·크기(0 = 원래)는 공유 서버 설정, [audioCodec] 은 **이 시청자** 가 받을 소리(raw·flac·opus).
     * 공유 서버는 소리를 늘 raw 로 잡고 중계기가 시청자마다 바꿔 보낸다.
     */
    data class Shared(val maxFps: Int, val audioCodec: String, val maxSize: Int = 0)

    /** attach 의 audioCodec 바이트: 1 raw, 2 flac, 3 opus(0·모름은 raw). */
    fun audioCodecByte(c: String): Int = when (c) { "flac" -> 2; "opus" -> 3; else -> 1 }
    fun audioCodecName(b: Int): String = when (b) { 2 -> "flac"; 3 -> "opus"; else -> "raw" }

    const val FLAG_AUDIO = 1
    const val FLAG_UDP = 2
    const val FLAG_ATTACH = 4
    const val FLAG_APPLY = 8
    /** IME_STATE 를 받는다(화면 키보드). 이 앱은 늘 세운다. */
    const val FLAG_IME = 16
    /** 원격 입력기 길(IME_INFO 받기, IME_EDIT 보내기). 이 앱은 늘 세운다. */
    const val FLAG_REMOTE_IME = 32
    /** 따라잡기 그리기 규칙을 지킨다(중계기가 대기열 넘침 때 스스로 다시 맞춰도 된다). 연결(RelayLink)은 늘 세운다. */
    const val FLAG_RESYNC = 64
    /** 16바이트 뒤에 설정 꼬리 8바이트([Settings])가 있다. 이것을 보낸 앱에게만 중계기가 OK 에 답 꼬리([Applied])를 붙인다. */
    const val FLAG_SETTINGS = 128
    const val CAP_OWN_IF_ALONE = 16
    const val OK_FEATURE_BITRATE = 2
    const val OK_FEATURE_CODEC = 8
    const val OK_FEATURE_PICK = 32
    const val CODEC_BIT_H264 = 1
    const val CODEC_BIT_H265 = 2
    const val PREF_AUTO = 0
    const val PREF_H264 = 1
    const val PREF_H265 = 2
    const val WHY_AUTO = 0
    const val WHY_USER = 1
    const val WHY_FALLBACK = 2
    const val PICK_OWN = 0
    const val PICK_FOLLOW = 1
    const val PICK_RECENT_CHANGE = 2
    const val PICK_APPLY = 3

    /** HELLO 설정 꼬리: [bitrateKbps] 0 은 중계기 기본값, [codecs] 는 받을 수 있는 코덱(H.264 는 꼭), [ownIfAlone] 은 혼자일 때만 적용. */
    data class Settings(val bitrateKbps: Int = 0, val codecs: Int = CODEC_BIT_H264, val codecPref: Int = PREF_AUTO, val ownIfAlone: Boolean = false)

    /**
     * attach OK 의 답 꼬리: 떠 있는 서버의 값. [capSupported] 가 거짓이면 그 인코더는 비트레이트를 무시한다. [encoder] 가 비면 기기의 기본.
     * [codecAvail] 은 중계기가 낼 수 있는 코덱. 예약 비트의 꼬리는 길이를 모르므로 그 뒤는 읽지 않는다(읽지 못한 칸은 기본값, [pick] 은 null).
     */
    data class Applied(val bitrateKbps: Int, val capSupported: Boolean, val encoder: String, val codecPref: Int = PREF_AUTO,
                       val codecAvail: Int = CODEC_BIT_H264, val codecWhy: Int = WHY_AUTO, val pick: Int? = null)

    /**
     * attach HELLO: 서버를 띄우지 않고 중계기의 공유 서버에 붙는다. [want] 는 서버가 없을 때 띄울 값,
     * [apply] 면 서버가 있어도 값이 다르면 그 값으로 다시 띄운다(다른 시청자는 다시 붙는다).
     */
    fun helloAttach(prefix: Int, audio: Boolean, udp: Boolean, want: Shared, apply: Boolean, ime: Boolean = true, remoteIme: Boolean = ime,
                    resync: Boolean = false, settings: Settings? = null): ByteArray =
        ByteBuffer.allocate(if (settings != null) 24 else 16).apply {
            put("SRLY".toByteArray()); put(VERSION.toByte()); putInt(0); putShort(prefix.toShort())
            put(((if (audio) FLAG_AUDIO else 0) or (if (udp) FLAG_UDP else 0) or FLAG_ATTACH or (if (apply) FLAG_APPLY else 0) or
                (if (ime) FLAG_IME else 0) or (if (remoteIme) FLAG_REMOTE_IME else 0) or (if (resync) FLAG_RESYNC else 0) or (if (settings != null) FLAG_SETTINGS else 0)).toByte())
            put(want.maxFps.toByte()); put(audioCodecByte(want.audioCodec).toByte()); putShort(want.maxSize.toShort())
            if (settings != null) {
                putInt(settings.bitrateKbps); put(0); put(settings.codecs.toByte()); put(settings.codecPref.toByte())
                put((if (settings.ownIfAlone) CAP_OWN_IF_ALONE else 0).toByte())
            }
        }.array()

    fun hello(scid: Int, prefix: Int, audio: Boolean, udp: Boolean): ByteArray =
        ByteBuffer.allocate(12).apply {
            put("SRLY".toByteArray()); put(VERSION.toByte()); putInt(scid); putShort(prefix.toShort())
            put(((if (audio) 1 else 0) or (if (udp) 2 else 0)).toByte())
        }.array()

    /** [shared]·[viewers] 는 attach OK에만, [features] 는 RESYNC 를 아는 중계기의 attach OK 에만(없으면 0). */
    class Ok(val session: Int, val token: Int, val udpPort: Int, val name: String, val videoCodec: Int,
             val shared: Shared? = null, val viewers: Int = 0, val features: Int = 0, val applied: Applied? = null) {
        /** 중계기가 RESYNC 를 받는다. */
        val resync: Boolean get() = features and OK_FEATURE_RESYNC != 0
    }

    fun decodeOk(p: ByteArray): Ok {
        if (p.size < 78) throw IOException("OK 가 짧다: ${p.size}")
        val b = ByteBuffer.wrap(p)
        val session = b.int; val token = b.int; val port = b.short.toInt() and 0xffff
        val nameBytes = ByteArray(64).also { b.get(it) }
        val end = nameBytes.indexOf(0).let { if (it < 0) 64 else it }
        val codec = b.int
        val name = String(nameBytes, 0, end, Charsets.UTF_8)
        if (b.remaining() < 5) return Ok(session, token, port, name, codec)
        val fps = b.get().toInt() and 0xff
        val ac = audioCodecName(b.get().toInt() and 0xff)
        val size = b.short.toInt() and 0xffff
        val viewers = b.get().toInt() and 0xff
        val features = if (b.hasRemaining()) b.get().toInt() and 0xff else 0
        return Ok(session, token, port, name, codec, Shared(fps, ac, size), viewers, features, decodeApplied(b, features))
    }

    private fun decodeApplied(b: ByteBuffer, features: Int): Applied? {
        fun has(bit: Int, n: Int) = features and bit != 0 && b.remaining() >= n
        fun u8() = b.get().toInt() and 0xff
        if (!has(OK_FEATURE_BITRATE, 6)) return null
        val kbps = b.int; val cap = u8() != 0; val n = u8()
        if (b.remaining() < n) return null
        var a = Applied(kbps, cap, String(ByteArray(n).also { b.get(it) }, Charsets.UTF_8))
        if (features and 4 != 0 || !has(OK_FEATURE_CODEC, 3)) return a
        a = a.copy(codecPref = u8(), codecAvail = u8(), codecWhy = u8())
        if (features and 16 != 0 || !has(OK_FEATURE_PICK, 1)) return a
        return a.copy(pick = u8().let { if (it <= PICK_APPLY) it else PICK_FOLLOW })
    }

    fun attach(session: Int, token: Int, stream: Int): ByteArray =
        ByteBuffer.allocate(9).putInt(session).putInt(token).put(stream.toByte()).array()

    fun udpHello(session: Int, token: Int): ByteArray =
        ByteBuffer.allocate(12).put(VERSION.toByte()).put(U_HELLO.toByte()).putShort(0).putInt(session).putInt(token).array()

    /** U_PING 과 왕복 꼬리: [rttT] 에 보낸 핑이 [rttMs] 만에 돌아왔다(아직 없으면 0). 옛 중계기도 받은 그대로 돌려준다. */
    fun udpPing(session: Int, t: Long, rttT: Long, rttMs: Long): ByteArray =
        ByteBuffer.allocate(26).put(VERSION.toByte()).put(U_PING.toByte()).putShort(0).putInt(session).putLong(t)
            .putLong(rttT).putShort(rttMs.coerceIn(0, 65535).toInt().toShort()).array()

    fun nack(session: Int, frame: Long, block: Int, shards: IntArray): ByteArray =
        ByteBuffer.allocate(14 + 2 * shards.size).apply {
            put(VERSION.toByte()); put(U_NACK.toByte()); putShort(0); putInt(session)
            putInt(frame.toInt()); put(block.toByte()); put(shards.size.toByte())
            shards.forEach { putShort(it.toShort()) }
        }.array()

    /** TCP 틀 하나 쓰기(부르는 쪽이 묶는다). */
    fun writeFrame(out: DataOutputStream, type: Int, payload: ByteArray, off: Int = 0, len: Int = payload.size) {
        out.writeByte(type); out.writeInt(len); out.write(payload, off, len); out.flush()
    }

    fun readFrame(input: DataInputStream): Pair<Int, ByteArray> {
        val type = input.readUnsignedByte()
        val len = input.readInt()
        if (len < 0 || len > MAX_FRAME) throw IOException("틀이 크다: $len")
        return type to ByteArray(len).also { input.readFully(it) }
    }

    /** VIDEO 머리(PROTOCOL.md). [b] 의 [off] 부터. */
    class VideoHeader(b: ByteArray, off: Int = 0) {
        private val bb = ByteBuffer.wrap(b, off, VIDEO_HEADER)
        val flags = bb.getShort(off + 2).toInt() and 0xffff
        val session = bb.getInt(off + 4)
        val frame = bb.getInt(off + 8).toLong() and 0xffffffffL
        val block = b[off + 12].toInt() and 0xff
        val blocks = b[off + 13].toInt() and 0xff
        val shard = b[off + 14].toInt() and 0xff
        val data = b[off + 15].toInt() and 0xff
        val parity = b[off + 16].toInt() and 0xff
        val shardSize = bb.getShort(off + 18).toInt() and 0xffff
        val frameLen = bb.getInt(off + 20)
        val head = bb.getLong(off + 24)
    }

    /** AUDIO 패킷. */
    class Audio(b: ByteArray, len: Int) {
        private val bb = ByteBuffer.wrap(b, 0, len)
        val flags = bb.getShort(2).toInt() and 0xffff
        val session = bb.getInt(4)
        val seq = bb.getInt(8).toLong() and 0xffffffffL
        val codec = bb.getInt(12)
        val head = bb.getLong(16)
        private val n = bb.getShort(24).toInt() and 0xffff
        private val pn = bb.getShort(26).toInt() and 0xffff
        val prevHead = bb.getLong(28)
        val data: ByteArray = b.copyOfRange(AUDIO_HEADER, AUDIO_HEADER + n)
        val prev: ByteArray = b.copyOfRange(AUDIO_HEADER + n, AUDIO_HEADER + n + pn)

        init { if (AUDIO_HEADER + n + pn > len) throw IOException("소리 패킷이 짧다") }
    }

    /** AUDIO_PIECE 패킷(PROTOCOL.md): 소리 프레임 하나의 데이터 조각 또는 패리티 조각. 조각 크기 = 패킷 길이 − 32. */
    class AudioPiece(b: ByteArray, len: Int) {
        init { if (len <= AUDIO_PIECE_HEADER) throw IOException("소리 조각이 짧다") }
        private val bb = ByteBuffer.wrap(b, 0, len)
        val flags = bb.getShort(2).toInt() and 0xffff
        val session = bb.getInt(4)
        val seq = bb.getInt(8).toLong() and 0xffffffffL
        val codec = bb.getInt(12)
        val head = bb.getLong(16)
        val frameLen = bb.getInt(24)
        val piece = b[28].toInt() and 0xff
        val data = b[29].toInt() and 0xff
        val parity = b[30].toInt() and 0xff
        val payload: ByteArray = b.copyOfRange(AUDIO_PIECE_HEADER, len)
    }
}

/** 중계기에 못 붙거나(연결·HELLO·UDP 무응답) 중계기가 거절했다. 앱은 다음 방식으로 내려간다. */
class RelayUnavailable(val reason: String, cause: Throwable? = null, /** 중계기 자체에 닿지 않았다(tcp-relay 도 안 된다). */ val relayDown: Boolean = false) :
    IOException("relay: $reason", cause) {
    /** 중계기는 답했고 느린 기기에서 서버가 아직 뜨는 중이다(ERR `shared_start_failed: starting`). 다시 붙으면 이어서 기다린다. */
    val starting get() = reason == "refused:shared_start_failed: starting"
}
