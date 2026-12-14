package io.github.tunameatball.scrcpyrelay.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StallWatchTest {
    /** 1초마다 깨는 감시: 2·5·10초에 한 번씩, 그 뒤 30초마다(40·70초). */
    @Test fun marksThenRepeat() {
        val w = StallWatch()
        val hits = (1L..75L).mapNotNull { s -> w.tick(0, s * 1_000)?.let { s } }
        assertEquals(listOf(2L, 5L, 10L, 40L, 70L), hits)
        assertTrue(w.reported)
    }

    @Test fun newPacketStartsOver() {
        val w = StallWatch()
        assertNull(w.tick(0, 1_000))
        assertEquals(2_000L, w.tick(0, 2_000))
        // 패킷이 왔다(마지막 시각이 바뀜): 처음부터, 2초 전에는 알리지 않는다.
        assertNull(w.tick(2_500, 3_000))
        assertFalse(w.reported)
        assertNull(w.tick(2_500, 4_000))
        assertEquals(2_100L, w.tick(2_500, 4_600))
    }

    /** 감시가 늦게 깨어 문턱 여럿을 한꺼번에 넘으면 한 줄만, 다음은 그다음 문턱. */
    @Test fun lateWakeReportsOnce() {
        val w = StallWatch()
        assertEquals(6_000L, w.tick(0, 6_000))
        assertNull(w.tick(0, 9_000))
        assertEquals(10_000L, w.tick(0, 10_000))
        assertNull(w.tick(0, 39_999))
        assertEquals(40_000L, w.tick(0, 40_000))
    }

    @Test fun openAtEndOnlyAboveMin() {
        assertNull(StallWatch.openAtEnd(1_000, 1_249, 250))
        assertEquals(250L, StallWatch.openAtEnd(1_000, 1_250, 250))
        assertEquals(12_000L, StallWatch.openAtEnd(0, 12_000, 250))
    }
}
