package io.github.tunameatball.scrcpyrelay.stats

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GopCatchupTest {
    /** 공용 표 protocol/catchup_vectors.json(웹 test/catchup.test.ts 와 같은 파일). */
    @Test fun sharedVectors() {
        val v = JSONObject(File("../../protocol/catchup_vectors.json").readText())
        val k = v.getJSONObject("consts")
        assertEquals(GopCatchup.FAST_WIN_MS, k.getDouble("fast_win_ms"), 0.0)
        assertEquals(GopCatchup.FAST_RATIO, k.getDouble("fast_ratio"), 0.0)
        assertEquals(GopCatchup.IDLE_MS, k.getDouble("idle_ms"), 0.0)
        val cases = v.getJSONArray("cases")
        assertTrue(cases.length() >= 15)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val ev = c.getJSONArray("events")
            val want = c.getJSONObject("expect")
            val g = GopCatchup(k.getLong("close_us"), k.getDouble("max_skip_ms"))
            // 두 번째는 reset 뒤 같은 답(앞 상태가 남지 않는다)
            repeat(2) {
                val draws = StringBuilder()
                for (j in 0 until ev.length()) {
                    val e = ev.getJSONArray(j)
                    when (e.getInt(0)) {
                        0 -> g.onInput(e.getLong(2), e.getDouble(1))
                        1 -> draws.append(if (g.draw(e.getLong(2), e.getDouble(1))) '1' else '0')
                        else -> draws.append(if (g.idle(e.getDouble(1))) '1' else '0')
                    }
                }
                assertEquals(name, want.getString("draws"), draws.toString())
                assertEquals(name, want.getString("why"), g.why)
                assertEquals(name, want.getInt("skip_n"), g.skipN)
                val r = want.optJSONObject("result")
                assertEquals(name, r?.let { GopCatchup.Result(it.getLong("ms"), it.getInt("frames"), it.getLong("span_ms"), it.getLong("backlog_max_ms")) }, g.result)
                g.reset()
                assertNull(name, g.result)
            }
        }
    }

    /** render=latest 로 버린 것도 [count] 로 센다. 결과는 한 번만 꺼낸다. */
    @Test fun countsDroppedOutputsAndTakesResultOnce() {
        val g = GopCatchup()
        g.onInput(0); g.onInput(16_667)
        assertTrue(g.draw(16_667, 5.0, count = 2))
        assertEquals(GopCatchup.Result(0, 2, 0, 0), g.takeResult())
        assertNull(g.takeResult())
        assertTrue(g.draw(33_334, 21.0))
        assertNull(g.takeResult())
    }
}
