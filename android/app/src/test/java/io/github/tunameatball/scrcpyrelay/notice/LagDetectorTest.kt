package io.github.tunameatball.scrcpyrelay.notice

import org.junit.Assert.*
import org.junit.Test

class LagDetectorTest {
    private val lag = LagDetector()
    private var n = 0
    private val starts = ArrayList<Double>()

    /** [ms] 동안 60fps 로, 프레임마다 [late] ms 늦게. */
    private fun play(ms: Long, late: (Int) -> Long = { 0 }) {
        repeat((ms * 60 / 1000).toInt()) { i ->
            val pts = n++ * 1_000_000L / 60
            lag.onFrame(pts, 1_000_000 + pts / 1000 + late(i))?.let { starts += it }
        }
    }

    @Test fun steadyDelayIsNotLag() { play(120_000) { 700 }; assertTrue(starts.isEmpty()) }

    @Test fun oneNoticeWhileLate() {
        play(10_000); play(1_500) { 500 }; play(3_000)
        assertTrue("짧은 밀림", starts.isEmpty())
        play(20_000) { 500 }
        assertEquals(1, starts.size); assertEquals(500.0, starts[0], 20.0); assertTrue(lag.lagging)
        play(6_000); assertFalse(lag.lagging)
        play(6_000) { 500 }; assertEquals(2, starts.size)
    }

    @Test fun belowThresholdAndSingleLateFrames() {
        play(10_000); play(20_000) { 250 }; play(10_000); play(20_000) { if (it % 10 == 0) 900 else 0 }
        assertTrue(starts.isEmpty())
    }

    // 붙을 때 먼저 받는 GOP: 2.5초 분량의 지난 프레임이 한꺼번에 온다.
    @Test fun gopAtStartAndAfterResync() {
        for (f in 0 until 150) assertNull(lag.onFrame(f * 1_000_000L / 60, 1_002_500 + f / 3L))
        n = 150; play(20_000)
        val from = n - 150; val at = 1_000_000 + n * 1000L / 60
        for (f in from until n) assertNull(lag.onFrame(f * 1_000_000L / 60, at + (f - from) / 3L))
        play(20_000)
        assertTrue(starts.isEmpty())
    }
}
