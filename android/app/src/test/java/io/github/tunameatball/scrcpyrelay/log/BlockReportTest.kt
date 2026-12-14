package io.github.tunameatball.scrcpyrelay.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BlockReportTest {
    @Test fun onlyAboveThreshold() {
        val r = BlockReport()
        assertNull(r.line(250, 0))
        assertEquals("block ms=251", r.line(251, 0))
    }

    /** 1분 5줄까지, 다음 창 첫 줄에 버린 수. */
    @Test fun fivePerMinute() {
        val r = BlockReport()
        val lines = (0 until 8).map { r.line(400, it * 1_000L) }
        assertEquals(5, lines.count { it != null })
        assertEquals("block ms=900 dropped_prev_window=3", r.line(900, 61_000))
        assertEquals("block ms=300", r.line(300, 62_000))
    }
}
