package io.github.tunameatball.scrcpyrelay.relay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 원격 입력기 IME_EDIT 바이트: protocol/ime_vectors.json(입력기 Wire·웹과 같은 표). */
class ImeEditTest {
    private val v = org.json.JSONObject(java.io.File("../../protocol/ime_vectors.json").readText())
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test fun vectors() {
        // edits(①·②) 와 compose(③) 를 함께 본다.
        val a = org.json.JSONArray().apply {
            for (k in listOf("edits", "compose")) v.optJSONArray(k)?.let { l -> for (i in 0 until l.length()) put(l.get(i)) }
        }
        for (i in 0 until a.length()) {
            val e = a.getJSONObject(i)
            val got = when (e.getString("op")) {
                "commit" -> ImeEdit.commit(e.getString("text"))
                "paste" -> ImeEdit.commit(e.getString("text"), sid = e.getInt("sid"), paste = true)
                "delete" -> ImeEdit.delete(e.getInt("before"), e.getInt("after"))
                "key" -> ImeEdit.key(e.getInt("keycode"), e.getInt("meta"))
                "action" -> ImeEdit.action()
                "compose" -> ImeEdit.compose(e.getString("text"), e.getInt("sid"))
                "finish" -> ImeEdit.finish(e.getInt("sid"))
                "hide" -> ImeEdit.hide(e.getInt("sid"))
                else -> error(e.getString("op"))
            }
            assertArrayEquals(e.getString("name"), hex(e.getString("hex")), got)
        }
    }

    /** 키보드 칸의 키 → 편집: 누름만, 지우기 → DELETE, Enter → ACTION, 방향키 → KEY. */
    @Test fun fromKey() {
        assertArrayEquals(ImeEdit.delete(1, 0), ImeEdit.fromKey(0, 67, 0))
        assertArrayEquals(ImeEdit.delete(0, 1), ImeEdit.fromKey(0, 112, 0))
        assertArrayEquals(ImeEdit.action(), ImeEdit.fromKey(0, 66, 0))
        assertArrayEquals(ImeEdit.key(21, 0), ImeEdit.fromKey(0, 21, 0))
        assertNull(ImeEdit.fromKey(1, 67, 0))
    }

    @Test fun chunksKeepSurrogates() {
        val s = "가".repeat(3999) + "👍" + "a"
        val c = ImeEdit.chunks(s)
        assertEquals(s, c.joinToString(""))
        assertEquals(3999, c[0].length) // 👍 를 반으로 자르지 않는다
    }

    @Test fun info() {
        val o = Any()
        ImeRemote.attach(o, send = {}, sendEdit = {})
        // 로그(android.util.Log)는 JVM 시험에서 못 부르므로 바뀌지 않는 줄만: 처음 down → down.
        ImeRemote.info(o, "ime=down extra=1")
        assertEquals(false, ImeRemote.linkUp)
        assertEquals(false, ImeRemote.sendEdit(ImeEdit.action()))
    }
}
