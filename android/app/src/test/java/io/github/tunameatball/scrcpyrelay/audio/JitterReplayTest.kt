package io.github.tunameatball.scrcpyrelay.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 실기기 LTE·Wi-Fi 흔들림 줄을 되살려 목표 버퍼 규칙을 잰다([JitterReplay]).
 * '이전' 은 배운 바닥을 한 tick 만에 풀어 없애는 설정(learnHoldMs=1)이다 — 30초 내림 셈보다 훨씬 먼저 사라져 0.3.1 규칙과 같은 수가 나온다
 * (바꾸기 전 코드로 잰 LTE 22:54·22:10·Wi-Fi 의 시드 5개 평균 바뀜·underrun·목표 평균이 같았다).
 */
class JitterReplayTest {
    private val seeds = listOf(1L, 2L, 3L)

    private class Avg(rs: List<JitterReplay.Result>) {
        val changes = rs.map { it.targetChanges }.average()
        val underruns = rs.map { it.underruns }.average()
        val meanTarget = rs.map { it.meanTargetMs }.average()
        val peak = rs.maxOf { it.peakTargetMs }
        val level = rs.map { it.meanLevelMs }.average()
        val tail = rs.map { it.tailMeanTargetMs }.average()
        override fun toString() = "changes=%.1f underruns=%.1f target_mean=%.1f target_peak=%d level_mean=%.1f tail_target=%.1f"
            .format(changes, underruns, meanTarget, peak, level, tail)
    }

    private fun measure(name: String, series: IntArray, jitter: Double, init: Int, tailFromMs: Long = 0): Pair<Avg, Avg> {
        val arr = seeds.map { JitterReplay.arrivals(series, jitter, it) }
        val before = Avg(arr.map { JitterReplay.run(it, init, TargetController(init, learnHoldMs = 1), tailFromMs) })
        val after = Avg(arr.map { JitterReplay.run(it, init, TargetController(init), tailFromMs) })
        println("$name before $before")
        println("$name after  $after")
        return before to after
    }

    /** LTE: 목표 바뀜은 절반 아래로, underrun 은 늘지 않는다. */
    @Test fun lteLessTwitchy() {
        for ((name, s) in listOf("LTE_2254" to JitterReplay.LTE_2254, "LTE_2210" to JitterReplay.LTE_2210)) {
            val (b, a) = measure(name, s, JitterReplay.LTE_JITTER_MS, TargetController.INIT_CELL_MS)
            assertTrue("$name before 가 실제처럼 출렁여야 한다: $b", b.changes >= 30)
            assertTrue("$name changes $b → $a", a.changes <= b.changes / 2)
            assertTrue("$name underruns $b → $a", a.underruns <= b.underruns)
            assertTrue("$name peak $a", a.peak <= 150)
        }
    }

    /** Wi-Fi(underrun 없음)는 그대로: 바뀜 1번(50→40), 목표 평균 같음. */
    @Test fun wifiUnchanged() {
        val (b, a) = measure("WIFI_0543", JitterReplay.WIFI_0543, JitterReplay.WIFI_JITTER_MS, TargetController.INIT_WIFI_MS)
        assertEquals(1.0, a.changes, 0.0)
        assertEquals(0.0, a.underruns, 0.0)
        assertEquals(b.changes, a.changes, 0.0)
        assertEquals(b.meanTarget, a.meanTarget, 0.01)
    }

    /** LTE 7.5분 뒤 Wi-Fi 10분: 배운 바닥이 조용함 3분으로 사라져 Wi-Fi 구간에서 다시 40 까지 내려간다. */
    @Test fun handoverToWifiForgets() {
        val s = JitterReplay.LTE_2254.copyOfRange(0, 90) + JitterReplay.WIFI_0543.copyOfRange(0, 120)
        val (_, a) = measure("HANDOVER", s, JitterReplay.WIFI_JITTER_MS, TargetController.INIT_CELL_MS, tailFromMs = 450_000)
        val ends = seeds.map { JitterReplay.run(JitterReplay.arrivals(s, JitterReplay.WIFI_JITTER_MS, it), 70).endTargetMs }
        assertEquals(listOf(40, 40, 40), ends)
        assertTrue("wifi tail $a", a.tail <= 65)
    }
}
