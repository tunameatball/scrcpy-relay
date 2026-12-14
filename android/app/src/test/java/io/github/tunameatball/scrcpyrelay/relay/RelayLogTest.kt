package io.github.tunameatball.scrcpyrelay.relay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/** 로그 올리기 틀(0.6.0, protocol/PROTOCOL.md "로그 올리기")을 가짜 중계기로 본다: 바이트 꼴, 조각, 이어 붙이기 불일치. */
class RelayLogTest {
    private class Fake {
        val server = ServerSocket(0)
        val files = HashMap<String, ByteArray>()
        val parts = HashMap<String, ByteArray>()
        val marks = ArrayList<String>()
        val seen = ArrayList<Int>()

        fun start() = thread(isDaemon = true) {
            server.accept().use { s ->
                val input = DataInputStream(BufferedInputStream(s.getInputStream()))
                val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                while (true) {
                    val (type, p) = runCatching { RelayProtocol.readFrame(input) }.getOrNull() ?: break
                    seen += type
                    val b = ByteBuffer.wrap(p)
                    val prefix = b.short.toInt()
                    check(prefix == 0x1234)
                    fun name(): String { val n = ByteArray(b.get().toInt() and 0xff); b.get(n); return String(n) }
                    fun info(size: Long) = RelayProtocol.writeFrame(out, RelayLog.T_LOG_INFO, ByteBuffer.allocate(24).putLong(size).putLong(0).putLong(1_700_000_000_000).array())
                    when (type) {
                        RelayLog.T_LOG_STAT -> info(files[name()]?.size?.toLong() ?: -1)
                        RelayLog.T_LOG_PUT -> {
                            val n = name(); val off = b.long.toInt(); val data = ByteArray(b.remaining()).also { b.get(it) }
                            val cur = if (off == 0) ByteArray(0) else parts[n] ?: ByteArray(0)
                            check(cur.size == off)
                            parts[n] = cur + data; info(parts[n]!!.size.toLong())
                        }
                        RelayLog.T_LOG_COMMIT -> {
                            val n = name(); val append = b.get().toInt() == 1; val expect = b.long
                            val part = parts.remove(n) ?: ByteArray(0)
                            val cur = files[n]
                            if (append && (cur?.size?.toLong() ?: -1) != expect) {
                                RelayProtocol.writeFrame(out, RelayProtocol.T_ERR, "mismatch ${cur?.size ?: -1}".toByteArray())
                            } else {
                                files[n] = if (append) cur!! + part else part; info(files[n]!!.size.toLong())
                            }
                        }
                        RelayLog.T_LOG_MARK -> { marks += String(ByteArray(b.remaining()).also { b.get(it) }); info(marks.size.toLong()) }
                    }
                }
            }
        }
    }

    @Test fun putInPiecesCommitAppendAndMark() {
        val f = Fake().also { it.start() }
        RelayLog.open("127.0.0.1", f.server.localPort).use { c ->
            assertEquals(-1L, c.stat(0x1234, "active.log.gz").size)
            assertEquals(1_700_000_000_000, c.stat(0x1234, "active.log.gz").serverMs)
            val big = ByteArray(RelayLog.MAX_PUT + 10) { it.toByte() }
            c.put(0x1234, "active.log.gz", 0, big, 0, RelayLog.MAX_PUT)
            c.put(0x1234, "active.log.gz", RelayLog.MAX_PUT.toLong(), big, RelayLog.MAX_PUT, 10)
            assertEquals(big.size.toLong(), c.commit(0x1234, "active.log.gz", append = false).size)
            assertArrayEquals(big, f.files["active.log.gz"])
            c.put(0x1234, "active.log.gz", 0, byteArrayOf(1, 2, 3))
            val e = runCatching { c.commit(0x1234, "active.log.gz", append = true, expect = 5) }.exceptionOrNull() as RelayLog.Refused
            assertEquals(big.size.toLong(), e.mismatchSize)
            c.put(0x1234, "active.log.gz", 0, byteArrayOf(1, 2, 3))
            assertEquals(big.size + 3L, c.commit(0x1234, "active.log.gz", append = true, expect = big.size.toLong()).size)
            c.mark(0x1234, "line one\nnext")
            assertEquals(listOf("line one next"), f.marks)
        }
    }
}
