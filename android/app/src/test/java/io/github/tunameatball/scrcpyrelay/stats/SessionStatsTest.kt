package io.github.tunameatball.scrcpyrelay.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionStatsTest {
    private val ms = 1_000_000L

    @Test
    fun packetWindowCountsBytesAndLargestGapsIncludingCurrentSilence() {
        val h = PacketHistory(2_000 * ms)
        // 0..900ms 에 17ms 간격 → 300ms 비고 → 몰려 옴
        var t = 0L
        repeat(54) { h.add(t, 1_000); t += 17 * ms }
        t += 300 * ms
        repeat(3) { h.add(t, 2_000); t += 2 * ms }
        val w = h.window(t + 100 * ms)
        assertEquals(57, w.count)
        assertEquals(54_000L + 6_000L, w.bytes)
        assertEquals(317, w.maxGapMs)
        assertEquals(listOf(317L, 102L, 17L, 17L, 17L), w.topGapsMs)
    }

    @Test
    fun histogramPercentiles() {
        val g = MsHistogram()
        assertNull(g.summary())
        repeat(95) { g.add(16) }
        repeat(4) { g.add(40) }
        g.add(5_000)
        assertEquals(Triple(16L, 16L, 5_000L), g.summary())
    }

    @Test
    fun minAvgText() {
        val m = MinAvg()
        assertEquals("-", m.text())
        listOf(-50, -60, -70).forEach(m::add)
        assertEquals("avg=-60 min=-70 n=3", m.text())
    }
}
