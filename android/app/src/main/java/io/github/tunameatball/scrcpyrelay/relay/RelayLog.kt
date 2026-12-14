package io.github.tunameatball.scrcpyrelay.relay

import io.github.tunameatball.scrcpyrelay.quietly
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer

/**
 * 중계기로 로그 올리기(0.6.0, protocol/PROTOCOL.md "로그 올리기"). 앱이 adb 로 하던 `viewer-logs/<접두>/` 쓰기를 중계기가 대신한다.
 * 연결 하나에 요청·답을 차례로 주고받는다(한 스레드에서만 쓴다). [close] 는 다른 스레드에서 불러도 된다(막힌 읽기를 깨운다).
 */
class RelayLog private constructor(private val sock: Socket) : Closeable {
    private val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
    private val input = DataInputStream(BufferedInputStream(sock.getInputStream()))

    /** LOG_INFO: 파일(또는 .part) 크기(없으면 −1), 접두 폴더 합계, 중계기 벽시계 ms. */
    data class Info(val size: Long, val dirTotal: Long, val serverMs: Long)

    /** 중계기가 거절했다(ERR). [reason] 은 `mismatch <size>`·`too_big`·`bad_name` 등. */
    class Refused(val reason: String) : IOException("relay log: $reason") {
        /** `mismatch <size>` 면 서버 쪽 지금 크기. */
        val mismatchSize: Long? get() = reason.takeIf { it.startsWith("mismatch ") }?.substringAfter(' ')?.trim()?.toLongOrNull()
    }

    fun stat(prefix: Int, name: String): Info = call(T_LOG_STAT, statPayload(prefix, name))

    /** `<name>.part` 의 [offset] 에 [data] 를 쓴다(0 이면 새로). 답의 size 는 .part 크기. */
    fun put(prefix: Int, name: String, offset: Long, data: ByteArray, from: Int = 0, len: Int = data.size): Info {
        require(len <= MAX_PUT)
        return call(T_LOG_PUT, putPayload(prefix, name, offset, data, from, len))
    }

    /** `.part` 를 [name] 으로(mode 0 바꾸기) 또는 뒤에 붙이기(mode 1, name 크기가 [expect] 일 때만 — 아니면 [Refused] mismatch). */
    fun commit(prefix: Int, name: String, append: Boolean, expect: Long = -1): Info {
        return call(T_LOG_COMMIT, commitPayload(prefix, name, append, expect))
    }

    /** marks.log 에 한 줄. */
    fun mark(prefix: Int, line: String): Info = call(T_LOG_MARK, markPayload(prefix, line))

    private fun call(type: Int, payload: ByteArray): Info {
        RelayProtocol.writeFrame(out, type, payload)
        val (t, p) = RelayProtocol.readFrame(input)
        if (t == RelayProtocol.T_ERR) throw Refused(String(p, Charsets.UTF_8))
        if (t != T_LOG_INFO) throw IOException("relay log: bad reply $t/${p.size}")
        return decodeInfo(p)
    }

    override fun close() = quietly { sock.close() }

    companion object {
        const val T_LOG_STAT = 0x18
        const val T_LOG_INFO = 0x19
        const val T_LOG_PUT = 0x1A
        const val T_LOG_COMMIT = 0x1B
        const val T_LOG_MARK = 0x1C
        /** LOG_PUT 한 틀의 데이터 상한(512KiB). */
        const val MAX_PUT = 512 * 1024
        const val MAX_MARK = 512

        // 틀 내용(PROTOCOL.md "로그 틀", 시험 벡터 protocol/vectors.json 의 log 와 같아야 한다).
        private fun head(prefix: Int, name: String, extra: Int): ByteBuffer {
            val n = name.toByteArray(Charsets.UTF_8)
            require(n.size in 1..255)
            return ByteBuffer.allocate(2 + 1 + n.size + extra).putShort(prefix.toShort()).put(n.size.toByte()).put(n)
        }
        fun statPayload(prefix: Int, name: String): ByteArray = head(prefix, name, 0).array()
        fun putPayload(prefix: Int, name: String, offset: Long, data: ByteArray, from: Int = 0, len: Int = data.size): ByteArray =
            head(prefix, name, 8 + len).putLong(offset).put(data, from, len).array()
        fun commitPayload(prefix: Int, name: String, append: Boolean, expect: Long): ByteArray =
            head(prefix, name, 9).put((if (append) 1 else 0).toByte()).putLong(expect).array()
        fun markPayload(prefix: Int, line: String): ByteArray {
            val b = line.replace("\n", " ").toByteArray(Charsets.UTF_8).let { if (it.size > MAX_MARK) it.copyOf(MAX_MARK) else it }
            return ByteBuffer.allocate(2 + b.size).putShort(prefix.toShort()).put(b).array()
        }
        fun decodeInfo(p: ByteArray): Info {
            if (p.size < 24) throw IOException("relay log: short info ${p.size}")
            val b = ByteBuffer.wrap(p)
            return Info(b.long, b.long, b.long)
        }

        fun open(host: String, port: Int, timeoutMs: Int = 5_000): RelayLog {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), timeoutMs)
                s.soTimeout = 15_000
                return RelayLog(s)
            } catch (e: IOException) {
                quietly { s.close() }
                throw e
            }
        }
    }
}
