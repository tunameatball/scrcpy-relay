package io.github.tunameatball.scrcpyrelay.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class WireTest {
    @Test fun editRoundTrip() {
        val c = Wire.decodeEdit(Wire.commit(7, "안녕 👍🏽")) as Wire.Edit.Commit
        assertEquals(7, c.sid); assertEquals("안녕 👍🏽", c.text); assertEquals(false, c.paste)
        assertEquals("commit n=5", c.describe()) // 글은 없고 코드 포인트 수만: 안·녕·공백·👍·🏽
    }

    @Test fun describeHasNoText() {
        val c = Wire.decodeEdit(Wire.commit(1, "secret", paste = true))
        assertEquals("paste n=6", c.describe())
        assertTrue(!c.describe().contains("secret"))
    }

    @Test fun deleteKeyAction() {
        val d = Wire.decodeEdit(Wire.delete(3, 1, 0)) as Wire.Edit.Delete
        assertEquals(1, d.before); assertEquals(0, d.after)
        val k = Wire.decodeEdit(Wire.key(3, 66, 0x1000)) as Wire.Edit.Key
        assertEquals(66, k.keyCode); assertEquals(0x1000, k.meta)
        assertTrue(Wire.decodeEdit(Wire.action(3)) is Wire.Edit.Action)
        assertTrue(Wire.decodeEdit(byteArrayOf(99, 0, 0, 0, 1)) is Wire.Edit.Unknown)
        val c = Wire.decodeEdit(Wire.compose(4, "한")) as Wire.Edit.Compose
        assertEquals(4, c.sid); assertEquals("한", c.text); assertEquals("compose n=1", c.describe())
        assertTrue(Wire.decodeEdit(Wire.finish(4)) is Wire.Edit.Finish)
        assertTrue(Wire.decodeEdit(Wire.hide(4)) is Wire.Edit.Hide)
    }

    @Test(expected = IllegalArgumentException::class) fun badTextLength() {
        Wire.decodeEdit(byteArrayOf(1, 0, 0, 0, 1, 0, 0, 0, 9, 65))
    }

    /** 앱 입력칸(0x80001, 0x2000006 = DONE|NO_FULLSCREEN)은 동작 DONE(6). 여러 줄·동작 없음은 Enter 키. */
    @Test fun actionRule() {
        assertEquals(6, Wire.editorAction(0x80001, 0x2000006))
        assertNull(Wire.editorAction(0x20001 /* MULTI_LINE */, 0x6))
        assertNull(Wire.editorAction(0x1, 0x1 /* NONE */))
        assertNull(Wire.editorAction(0x1, 0x40000006 /* NO_ENTER_ACTION */))
    }

    @Test fun kinds() {
        assertEquals("text", Wire.kind(0x80001))
        assertEquals("password", Wire.kind(0x81))
        assertEquals("password", Wire.kind(0x12))
        assertEquals("number", Wire.kind(0x2))
        assertEquals("multiline", Wire.kind(0x20001))
        assertEquals("none", Wire.kind(0))
    }

    @Test fun frames() {
        val bo = ByteArrayOutputStream()
        Wire.writeFrame(DataOutputStream(bo), Wire.T_EDIT, Wire.action(1))
        val (t, p) = Wire.readFrame(DataInputStream(ByteArrayInputStream(bo.toByteArray())))
        assertEquals(Wire.T_EDIT, t); assertEquals(5, p.size)
    }
}

/** protocol/ime_vectors.json 을 읽어 앱·웹과 같은 바이트인지. */
class ImeVectorsTest {
    @Test fun vectors() {
        val txt = java.io.File("../../protocol/ime_vectors.json").readText()
        // org.json 없이: "hex": "…" 와 "op": "…" 를 차례로 뽑는다(표가 단순하다).
        val ops = Regex("\"op\": \"(\\w+)\"").findAll(txt).map { it.groupValues[1] }.toList()
        val hexes = Regex("\"hex\": \"([0-9a-f]+)\"").findAll(txt).map { it.groupValues[1] }.toList()
        assertEquals(ops.size, hexes.size)
        for ((op, h) in ops.zip(hexes)) {
            val b = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            val e = Wire.decodeEdit(b)
            val ok = when (op) {
                "commit" -> e is Wire.Edit.Commit && !e.paste
                "paste" -> e is Wire.Edit.Commit && e.paste
                "delete" -> e is Wire.Edit.Delete
                "key" -> e is Wire.Edit.Key
                "action" -> e is Wire.Edit.Action
                "compose" -> e is Wire.Edit.Compose
                "finish" -> e is Wire.Edit.Finish
                "hide" -> e is Wire.Edit.Hide
                else -> false
            }
            assertTrue("$op $h", ok)
        }
        val first = Wire.decodeEdit(Wire.commit(0, "Hello, World! 123"))
        assertEquals("Hello, World! 123", (first as Wire.Edit.Commit).text)
        assertEquals(hexes[0], Wire.commit(0, "Hello, World! 123").joinToString("") { "%02x".format(it) })
    }
}
