package io.github.tunameatball.scrcpyrelay.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Closeable
import java.io.EOFException
import java.io.IOException

/** 중계기가 30초 쉰 로그 연결을 닫는 것(실기기 0.6.2 Upload fail EOFException 7번)에 맞춘 이어 쓰기 규칙. */
class ReusedConnTest {
    /** 중계기 쪽 흉내: 열린 시각부터 [idleCloseMs] 넘게 안 쓰면 닫혀 있다. */
    private class Fake(val id: Int, val clock: () -> Long, val idleCloseMs: Long = 30_000) : Closeable {
        var closed = false
        var last = clock()
        fun call(): Int {
            if (closed || clock() - last >= idleCloseMs) { closed = true; throw EOFException() }
            last = clock()
            return id
        }
        override fun close() { closed = true }
    }

    private var now = 0L
    private val opened = mutableListOf<Fake>()
    private fun conns(maxIdle: Long = ReusedConn.MAX_IDLE_MS) =
        ReusedConn({ Fake(opened.size + 1, { now }).also { opened += it } }, { now }, maxIdle)

    /** 실기기 로그: 20:21:35 시계 → 20:22:05.5 올리기(30.05초). 0.6.2 는 같은 연결로 EOF, 이제는 쉰 연결을 미리 새로 연다. */
    @Test fun idleOverLimitOpensNewBeforeRelayCloses() {
        val c = conns()
        assertEquals(1, c.use { it.call() })
        now += 30_050
        assertEquals(2, c.use { it.call() })
        assertTrue(opened[0].closed)
        assertEquals(2, opened.size)
    }

    @Test fun shortIdleReusesSameConnection() {
        val c = conns()
        c.use { it.call() }
        now += 5_000
        assertEquals(1, c.use { it.call() })
        assertEquals(1, opened.size)
    }

    /** 덜 쉬었는데 닫혀 있으면(중계기 재시작 등) 새 연결로 한 번 더. */
    @Test fun reusedConnectionFailureRetriesOnceOnNew() {
        val c = conns()
        c.use { it.call() }
        opened[0].closed = true
        val retries = mutableListOf<IOException>()
        assertEquals(2, c.use(onRetry = { retries += it }) { it.call() })
        assertEquals(1, retries.size)
        assertTrue(retries[0] is EOFException)
    }

    /** 새로 연 연결에서 난 실패는 다시 하지 않는다(망이 정말 안 될 때 두 번 기다리지 않게). */
    @Test fun freshConnectionFailureDoesNotRetry() {
        val c = conns()
        var calls = 0
        try { c.use { calls++; throw EOFException() }; fail() } catch (_: EOFException) {}
        assertEquals(1, calls)
        assertFalse(c.isOpen)
    }

    /** 중계기 ERR(거절)·취소처럼 다시 해도 소용없는 것은 다시 하지 않는다. */
    @Test fun nonRetryableIsNotRetried() {
        val c = conns()
        c.use { it.call() }
        var calls = 0
        class Refused : IOException("relay log: no")
        try { c.use(retryable = { it !is Refused }) { calls++; throw Refused() }; fail() } catch (_: Refused) {}
        assertEquals(1, calls)
        assertFalse(c.isOpen)
    }

    /** 다시 한 것도 실패하면 그 예외를 내고 연결은 닫혀 있다. */
    @Test fun retryFailureThrowsAndCloses() {
        val c = conns()
        c.use { it.call() }
        var calls = 0
        try { c.use { calls++; throw EOFException("n$calls") }; fail() } catch (e: EOFException) { assertEquals("n2", e.message) }
        assertEquals(2, calls)
        assertFalse(c.isOpen)
    }

    /** 60초마다 시계, 그 사이 30초 뒤 올리기(실기기 순서): 한 번도 EOF 를 받지 않는다. */
    @Test fun clockAndUploadScheduleNeverHitsIdleClose() {
        val c = conns()
        var retries = 0
        repeat(10) {
            c.use(onRetry = { retries++ }) { it.call() } // 시계
            now += 30_050
            c.use(onRetry = { retries++ }) { it.call() } // 연결 뒤 올리기
            now += 29_950
        }
        assertEquals(0, retries)
    }
}
