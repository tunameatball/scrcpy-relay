package io.github.tunameatball.scrcpyrelay.stats

import org.junit.Assert.assertEquals
import org.junit.Test

class StallLimiterTest {
    @Test
    fun capsAtTwentyPerFiveSecondsAndReportsDropped() {
        val l = StallLimiter()
        var allowed = 0
        for (i in 0 until 50) if (l.allow(1_000L + i * 10).first) allowed++
        assertEquals(20, allowed)
        // 다음 창의 첫 줄은 지난 창에서 버린 30개를 알린다
        assertEquals(true to 30, l.allow(6_100))
        assertEquals(true to 0, l.allow(6_200))
    }
}
