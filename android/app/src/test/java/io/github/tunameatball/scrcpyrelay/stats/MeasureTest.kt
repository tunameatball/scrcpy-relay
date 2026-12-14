package io.github.tunameatball.scrcpyrelay.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MeasureTest {
    @Test fun quantileSameRuleEverywhere() {
        assertEquals(0, Quantile.index(1, 95))
        assertEquals(19, Quantile.index(21, 95)) // (21−1)·0.95 = 19 — 부동소수로 18 이 되지 않는다
        assertEquals(94, Quantile.index(100, 95))
        assertEquals(2, Quantile.ofInts(listOf(4, 1, 3, 2), 50)) // 아래쪽 중앙
        assertNull(Quantile.ofInts(emptyList(), 95))
        assertEquals(Double.NaN, Quantile.ofDoubles(emptyList(), 95), 0.0)
    }

    @Test fun samplesDrainAndOverflow() {
        val s = Samples(capacity = 4, overAt = 100)
        assertNull(s.drain())
        listOf(10L, 200L, 30L, 40L, 50L, 60L).forEach(s::add) // 넘쳐 10·200 이 덮인다
        val d = s.drain()!!
        assertEquals(6, d.n)
        assertEquals(200, d.max) // 덮인 것도 최댓값·넘음 셈에 든다
        assertEquals(1, d.over)
        assertEquals(40, d.p50) // 남은 30,40,50,60
        assertEquals(50, d.p95)
        assertNull(s.drain())
    }

    @Test fun slidingMinRolls() {
        val m = SlidingMin(10)
        m.add(5, 0); m.add(3, 1)
        assertEquals(3L, m.get())
        m.add(9, 5) // 반 창: 앞 칸으로
        assertEquals(3L, m.get())
        m.add(8, 10) // 또 반 창: 3 이 빠진다
        assertEquals(8L, m.get())
        m.reset()
        assertNull(m.get())
    }

    @Test fun ptsTimesFindsNewestAndForgetsOverwritten() {
        val p = PtsTimes(3)
        p.put(1, 100); p.put(2, 200); p.put(3, 300)
        assertEquals(200, p.find(2))
        p.put(4, 400)
        assertEquals(-1, p.find(1))
        assertEquals(400, p.find(4))
        p.clear()
        assertEquals(-1, p.find(4))
    }

    @Test fun netKind() {
        assertEquals("wifi", NetKind.of("transport=wifi+vpn rssi=-50 vpn=true"))
        assertEquals("cell", NetKind.of("transport=cellular+vpn dbm=-100"))
        assertEquals("cell", NetKind.of("transport=cell"))
        assertEquals("eth", NetKind.of("transport=ethernet"))
        assertEquals("none", NetKind.of("transport=-"))
        assertEquals("none", NetKind.of(""))
        assertEquals("other", NetKind.of("transport=vpn"))
    }

    @Test fun histogramCountOver() {
        val h = MsHistogram()
        listOf(50L, 100L, 101L, 3_000L).forEach(h::add)
        assertEquals(4, h.count())
        assertEquals(2, h.countOver(100))
    }
}
