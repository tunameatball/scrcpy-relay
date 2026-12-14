package io.github.tunameatball.scrcpyrelay.stats

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameStatsTest {
    private val ms = 1_000_000L

    @Test
    fun steadyStreamHasNoGapsOrJitter() {
        val s = FrameStats()
        for (i in 0 until 120) {
            val t = i * 16_667L // µs
            s.onPacket(t, 1_000 * ms + t * 1000, 2_000)
            s.onOutput(t, 1_000 * ms + t * 1000 + 5 * ms)
        }
        val r = s.summary(1_000 * ms + 119 * 16_667_000L + 5 * ms)
        assertEquals(16.7, r.srcP95, 0.1)
        assertEquals(0, r.srcGaps)
        assertEquals(0.0, r.jitterP95, 0.01)
        assertEquals(5.0, r.latencyP95, 0.01)
        assertEquals(0L, r.drops)
    }

    @Test
    fun countsServerGapsAndNetworkJitterSeparately() {
        val s = FrameStats()
        var arrival = 0L
        for (i in 0 until 60) {
            // 10번째마다 서버가 두 프레임을 건너뛴다(pts 50ms, 설정 간격의 2배를 넘음), 7번째마다 도착이 20ms 늦는다.
            val pts = i * 16_667L + (i / 10) * 2 * 16_667L
            arrival = pts * 1000 + if (i % 7 == 0) 20 * ms else 0
            s.onPacket(pts, arrival, 2_000)
            s.onOutput(pts, arrival + 3 * ms)
        }
        val r = s.summary(arrival + 3 * ms)
        assertEquals(5, r.srcGaps)
        assertEquals(50.0, r.srcMax, 0.1)
        assertEquals(20.0, r.jitterP95, 0.5)
    }

    @Test
    fun framesThatNeverComeOutAreDrops() {
        val s = FrameStats()
        s.onPacket(0, 0, 100)
        s.onPacket(16_667, 16 * ms, 100)
        s.onOutput(16_667, 20 * ms)
        assertEquals(1L, s.summary(600 * ms).drops)
    }

    /** 30fps 설정에서 60fps 를 솎아 생기는 33·50ms 간격은 세지 않는다(2배 = 66.7ms 를 넘을 때만). */
    @Test
    fun thirtyFpsDecimationIsNotAGap() {
        val s = FrameStats(frameIntervalMs = 1000.0 / 30)
        var pts = 0L
        for (i in 0 until 60) {
            s.onPacket(pts, pts * 1000, 2_000)
            pts += if (i % 3 == 0) 50_000 else 33_333
        }
        s.onPacket(pts + 70_000, (pts + 70_000) * 1000, 2_000)
        assertEquals(1, s.summary((pts + 70_000) * 1000).srcGaps)
    }

    @Test
    fun screenTemplateGetsSameValuesAsLogLine() {
        val s = FrameStats()
        for (i in 0 until 30) { val t = i * 16_667L; s.onPacket(t, 1_000 * ms + t * 1000, 2_000); s.onOutput(t, 1_000 * ms + t * 1000 + 5 * ms) }
        val r = s.summary(1_000 * ms + 29 * 16_667_000L + 5 * ms)
        // values-ko 의 info_stats 와 같은 틀: 로그 줄과 글자 하나까지 같아야 한다(값 순서·자릿수 확인).
        val ko = "src 평균 %1\$s · p95 %2\$s · 최대 %3\$s · 긴 간격 %4\$s\nnet p95 %5\$s · 최대 %6\$s · 지터 p95 %7\$s · IDR %8\$s개 +%9\$s\n" +
            "out p95 %10\$s · 최대 %11\$s · 지연 p95 %12\$s · 최대 %13\$s · 드롭 %14\$s"
        assertEquals(FrameStats.format(r), FrameStats.format(ko, r))
    }
}
