package io.github.tunameatball.scrcpyrelay.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogcatDedupeTest {
    @Test
    fun firstLineThenRepeatSummaryAtWindowEnd() {
        val d = LogcatDedupe(5_000)
        val msg = "Access denied finding property 'vendor.display.enable_optimal_refresh_rate'"
        assertTrue(d.offer("libc", msg, 0))
        for (t in 1..7) assertFalse(d.offer("libc", msg, t * 500L))
        assertTrue(d.offer("Other", "x", 600))
        assertEquals(emptyList<String>(), d.flush(4_999))
        val out = d.flush(5_000)
        assertEquals(1, out.size)
        assertTrue(out[0].startsWith("repeat n=7 window_ms=5000 tag=libc msg="))
        // 창이 끝난 뒤 같은 줄은 다시 첫 줄로 쓴다
        assertTrue(d.offer("libc", msg, 5_100))
    }

    @Test
    fun noSummaryWhenNotRepeated() {
        val d = LogcatDedupe(5_000)
        assertTrue(d.offer("A", "once", 0))
        assertEquals(emptyList<String>(), d.flush(6_000))
    }

    /** 0.1.21: 닫을 때 slot 번호만 바뀌는 BufferQueueProducer 줄 60개가 한 줄 + repeat 한 줄이 된다. */
    @Test
    fun linesDifferingOnlyInNumbersFold() {
        val d = LogcatDedupe(5_000)
        assertTrue(d.offer("BufferQueueProducer", "[SurfaceView[io.github.tunameatball.scrcpyrelay/io.github.tunameatball.scrcpyrelay.ViewerActivity]#12(BLAST Consumer)12](id:5e2a0000000c,api:3,p:1234,c:1234) detachBuffer: slot 3 is not owned by the producer (state = FREE)", 0))
        for (n in 0..58) assertFalse(d.offer("BufferQueueProducer", "[SurfaceView[io.github.tunameatball.scrcpyrelay/io.github.tunameatball.scrcpyrelay.ViewerActivity]#12(BLAST Consumer)12](id:5e2a0000000c,api:3,p:1234,c:1234) detachBuffer: slot $n is not owned by the producer (state = FREE)", 10L + n))
        val out = d.flush(5_000)
        assertEquals(1, out.size)
        assertTrue(out[0].startsWith("repeat n=59 "))
    }
}
