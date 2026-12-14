package io.github.tunameatball.scrcpyrelay

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * protocol/touch_hold_vectors.json(앱 TouchHold·웹 input/touchhold.ts 공용 시험 표)을 앱 TouchHold 로 돌린다.
 * 웹은 web/test/touchhold.test.ts 가 같은 표를 본다. 걸음마다 시계를 t 로 옮긴 뒤(그 사이 타이머를 차례로) op 를 한다.
 */
class TouchHoldVectorsTest {
    private class Clock {
        var now = 0L
        private val tasks = ArrayList<Pair<Long, () -> Unit>>()
        fun later(d: Long, r: () -> Unit) { tasks += (now + d) to r }
        fun advance(to: Long) {
            while (true) {
                val next = tasks.filter { it.first <= to }.minByOrNull { it.first } ?: break
                tasks.remove(next); now = next.first; next.second()
            }
            now = maxOf(now, to)
        }
    }

    private fun action(name: String) = when (name) {
        "DOWN" -> TouchHold.DOWN; "UP" -> TouchHold.UP; "MOVE" -> TouchHold.MOVE; "CANCEL" -> TouchHold.CANCEL
        else -> error("모르는 동작 $name")
    }

    @Test fun sharedVectors() {
        val cases = JSONObject(File("../../protocol/touch_hold_vectors.json").readText()).getJSONArray("cases")
        assertEquals("표의 장면 수", 7, cases.length())
        for (c in 0 until cases.length()) runCase(cases.getJSONObject(c))
    }

    private fun runCase(k: JSONObject) {
        val name = k.getString("name")
        val clock = Clock()
        val sent = ArrayList<Triple<Long, Int, Long>>()
        val h = TouchHold(k.getLong("hold_ms"), { sent += Triple(clock.now, it.action, it.id) }, clock::later)
        val steps = k.getJSONArray("steps")
        for (i in 0 until steps.length()) {
            val s = steps.getJSONObject(i)
            val t = s.getLong("t")
            clock.advance(t)
            val at = "$name #$i(${s.getString("op")})"
            fun ev() = TouchEv(action(s.getString("a")), s.getLong("id"), 10, 20, if (s.getString("a") == "UP") 0f else 1f, t)
            when (s.getString("op")) {
                "down" -> h.down(ev())
                "event" -> h.event(ev(), last = s.optBoolean("last", false))
                "discard" -> assertEquals(at, s.getInt("want"), h.discard())
                "holding" -> assertEquals(at, s.getBoolean("want"), h.isHolding)
                "sent_n" -> assertEquals(at, s.getInt("want"), sent.size)
                "advance" -> {}
                else -> error("$at: 모르는 op")
            }
        }
        val want = k.getJSONArray("sent").let { a -> (0 until a.length()).map { row(it, a) } }
        assertEquals(name, want, sent)
    }

    private fun row(i: Int, a: JSONArray): Triple<Long, Int, Long> {
        val r = a.getJSONArray(i)
        return Triple(r.getLong(0), action(r.getString(1)), r.getLong(2))
    }
}
