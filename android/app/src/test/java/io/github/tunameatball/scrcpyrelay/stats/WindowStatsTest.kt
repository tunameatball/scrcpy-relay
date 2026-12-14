package io.github.tunameatball.scrcpyrelay.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WindowStatsTest {
    @Test
    fun rttMedianMaxAndDrain() {
        val w = RttWindow()
        assertNull(w.drain())
        listOf(40L, 12L, 15L, 13L, 90L).forEach(w::add)
        assertEquals(Triple(15L, 90L, 5), w.drain())
        listOf(10L, 20L).forEach(w::add)
        assertEquals(Triple(15L, 20L, 2), w.drain())
        assertNull(w.drain())
    }

    @Test
    fun inputCountsAndMaxesResetOnDrain() {
        val s = InputStats()
        s.queued(InputStats.Kind.TOUCH, 0)
        s.queued(InputStats.Kind.TOUCH, 3)
        s.queued(InputStats.Kind.KEY, 1)
        s.wrote(4); s.wrote(11); s.wrote(2)
        assertEquals(InputStats.Snapshot(2, 1, 11, 3), s.drain())
        assertEquals(InputStats.Snapshot(0, 0, 0, 0), s.drain())
    }
}
