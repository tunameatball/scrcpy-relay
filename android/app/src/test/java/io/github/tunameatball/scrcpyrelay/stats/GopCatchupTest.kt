package io.github.tunameatball.scrcpyrelay.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GopCatchupTest {
    /** 2.4초 GOP(60fps 144장)가 한꺼번에 들어오고 디코더가 3ms 마다 하나씩 풀면, 마지막 것에 붙을 때 따라잡는다. */
    @Test fun lateJoinBacklogCatchesUp() {
        val g = GopCatchup()
        val frameUs = 16_667L
        for (i in 0 until 144) g.onInput(i * frameUs)
        var t = 1_000_000_000L
        var r: GopCatchup.Result? = null
        for (i in 0 until 144) {
            t += 3_000_000
            r = g.onOutput(i * frameUs, t) ?: continue
            break
        }
        r!!
        assertEquals(142, r.frames) // 들어온 가장 새 것(143)과 34ms 안: 142번째(0부터 141)
        assertEquals(423, r.ms)
        assertEquals(2350, r.spanMs)
        assertEquals(2383, r.backlogMaxMs)
        assertNull(g.onOutput(144 * frameUs, t + 16_000_000)) // 한 번만
    }

    /** 실시간이면(밀린 것 없음) 첫 출력에서 바로 따라잡은 것이다. render=latest 로 버린 것도 센다. */
    @Test fun liveIsImmediate() {
        val g = GopCatchup()
        g.onInput(0); g.onInput(16_667)
        val r = g.onOutput(16_667, 5_000_000, count = 2)!!
        assertEquals(0, r.ms); assertEquals(2, r.frames); assertEquals(0, r.spanMs)
        g.reset()
        g.onInput(1_000_000)
        assertEquals(0L, g.onOutput(1_000_000, 9_000_000)!!.ms)
    }
}
