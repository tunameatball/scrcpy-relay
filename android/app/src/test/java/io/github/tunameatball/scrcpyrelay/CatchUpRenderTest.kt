package io.github.tunameatball.scrcpyrelay

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 따라잡기 그리기 규칙 — protocol/resync_vectors.json "render"(웹과 같은 표)와 시간 넘김. */
class CatchUpRenderTest {
    @Test fun sharedRenderVectors() {
        val cases = JSONObject(File("../../protocol/resync_vectors.json").readText()).getJSONArray("render")
        assertTrue(cases.length() >= 4)
        for (c in 0 until cases.length()) {
            val k = cases.getJSONObject(c)
            val r = CatchUpRender()
            val ops = k.getJSONArray("ops")
            for (i in 0 until ops.length()) {
                val o = ops.getJSONObject(i)
                when (o.getString("op")) {
                    "session" -> r.session()
                    "catchup" -> r.catchUp(o.getLong("pts"), 0, "test")
                    "out" -> assertEquals("${k.getString("name")} #$i", o.getString("want"), r.decide(o.getLong("pts"), 0).name.lowercase())
                }
            }
        }
    }

    @Test fun timeoutClearsTarget() {
        val r = CatchUpRender(timeoutMs = 5_000)
        r.decide(100, 0)
        r.catchUp(10_000_000, 1_000, "udp_loss")
        assertEquals(CatchUpRender.Out.CATCHUP, r.decide(200, 2_000))
        // 목표에 못 닿았는데 5초가 지났다: 버리고 늘 규칙대로.
        assertEquals(CatchUpRender.Out.RENDER, r.decide(300, 6_001))
        val d = r.takeDone()
        assertNotNull(d); assertTrue(d!!.timedOut); assertEquals(1, d.catchupN)
    }

    @Test fun unknownTargetTimesFirstRender() {
        val r = CatchUpRender()
        r.decide(100, 0)
        r.catchUp(-1, 10, "udp_loss")
        assertEquals(CatchUpRender.Out.OLD, r.decide(50, 20))
        assertEquals(CatchUpRender.Out.RENDER_DONE, r.decide(150, 40))
        assertEquals(30L, r.takeDone()!!.ms)
    }
}
