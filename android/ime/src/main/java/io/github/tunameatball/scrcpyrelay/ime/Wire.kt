package io.github.tunameatball.scrcpyrelay.ime

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer

/**
 * 중계기 ↔ RemoteIme 의 바이트 꼴(protocol/PROTOCOL.md "원격 입력기"). 안드로이드와 떨어져 있어 단위 시험으로 본다.
 *
 * 틀: `type u8 · len u32 · payload` (중계기 TCP 틀과 같은 꼴).
 * - IME → 중계기: [T_HELLO] `v=2 app=<판> vc=<versionCode>`, [T_STATE] 한 줄 k=v(포커스·종류, 글은 없다), [T_PONG],
 *   [T_AUTH_MAC] 도전값의 답(32바이트, nonce 가 없으면 빈 답, [ImeAuth])
 * - 중계기 → IME: [T_EDIT] 클라이언트 IME_EDIT 의 payload 그대로, [T_PING], [T_AUTH] 도전값(16바이트)
 *
 * EDIT payload: `op u8 · sid u32 · …` ([Edit]).
 */
object Wire {
    const val T_HELLO = 0x01
    const val T_STATE = 0x02
    const val T_AUTH_MAC = 0x03
    const val T_PONG = 0x12
    const val T_EDIT = 0x10
    const val T_PING = 0x11
    const val T_AUTH = 0x13

    /** 틀 하나의 상한. 글 하나(붙여넣기)가 이만큼을 넘지 않게 클라이언트가 나눈다. */
    const val MAX_FRAME = 1 shl 20

    const val OP_COMMIT = 1
    const val OP_COMPOSE = 2 // 조합(③)
    const val OP_FINISH = 3  // 조합(③)
    const val OP_DELETE = 4
    const val OP_KEY = 5
    const val OP_ACTION = 6
    const val OP_SELECT_ALL = 7
    const val OP_PASTE = 8
    /** 클라이언트가 키보드를 닫았다 — 입력기를 숨긴다(실제 폰에서 키보드를 내린 것처럼, 앱 입력창도 닫힌다). */
    const val OP_HIDE = 9

    fun readFrame(input: DataInputStream): Pair<Int, ByteArray> {
        val type = input.read()
        if (type < 0) throw EOFException()
        val len = input.readInt()
        if (len < 0 || len > MAX_FRAME) throw java.io.IOException("frame too large: $len")
        val p = ByteArray(len)
        input.readFully(p)
        return type to p
    }

    fun writeFrame(out: DataOutputStream, type: Int, p: ByteArray) {
        out.writeByte(type)
        out.writeInt(p.size)
        out.write(p)
        out.flush()
    }

    /** 편집 하나. 글은 [text], 지우기는 [before]·[after], 키는 [keyCode]·[meta]. */
    sealed class Edit(val sid: Int) {
        class Commit(sid: Int, val text: String, val paste: Boolean) : Edit(sid)
        /** ③ 조합: 지금 칸의 조합 글을 [text] 로(빈 글 = 조합 지우기). sid 가 지금 칸과 다르면 버린다. */
        class Compose(sid: Int, val text: String) : Edit(sid)
        class Finish(sid: Int) : Edit(sid)
        class Hide(sid: Int) : Edit(sid)
        class Delete(sid: Int, val before: Int, val after: Int) : Edit(sid)
        class Key(sid: Int, val keyCode: Int, val meta: Int) : Edit(sid)
        class Action(sid: Int) : Edit(sid)
        class SelectAll(sid: Int) : Edit(sid)
        /** 모르는 op: 버린다. */
        class Unknown(sid: Int, val op: Int) : Edit(sid)

        /** 로그 이름(글은 남기지 않는다: 글자 수만). */
        fun describe(): String = when (this) {
            is Commit -> "${if (paste) "paste" else "commit"} n=${text.codePointCount(0, text.length)}"
            is Compose -> "compose n=${text.codePointCount(0, text.length)}"
            is Finish -> "finish"
            is Hide -> "hide"
            is Delete -> "delete before=$before after=$after"
            is Key -> "key code=$keyCode meta=$meta"
            is Action -> "action"
            is SelectAll -> "select_all"
            is Unknown -> "unknown op=$op"
        }
    }

    /** EDIT payload 읽기. 꼴이 틀리면 IllegalArgumentException. */
    fun decodeEdit(p: ByteArray): Edit {
        require(p.size >= 5) { "short edit" }
        val b = ByteBuffer.wrap(p)
        val op = b.get().toInt() and 0xff
        val sid = b.int
        fun text(): String {
            require(b.remaining() >= 4) { "short text" }
            val n = b.int
            require(n in 0..b.remaining()) { "bad text len" }
            val t = ByteArray(n); b.get(t)
            return String(t, Charsets.UTF_8)
        }
        return when (op) {
            OP_COMMIT -> Edit.Commit(sid, text(), paste = false)
            OP_PASTE -> Edit.Commit(sid, text(), paste = true)
            OP_COMPOSE -> Edit.Compose(sid, text())
            OP_FINISH -> Edit.Finish(sid)
            OP_HIDE -> Edit.Hide(sid)
            OP_DELETE -> { require(b.remaining() >= 4) { "short delete" }; Edit.Delete(sid, b.short.toInt() and 0xffff, b.short.toInt() and 0xffff) }
            OP_KEY -> { require(b.remaining() >= 6) { "short key" }; Edit.Key(sid, b.short.toInt() and 0xffff, b.int) }
            OP_ACTION -> Edit.Action(sid)
            OP_SELECT_ALL -> Edit.SelectAll(sid)
            else -> Edit.Unknown(sid, op)
        }
    }

    /** 편집 만들기(클라이언트·시험이 쓴다. 앱은 같은 꼴을 따로 갖는다 — 시험 벡터로 맞춘다). */
    fun commit(sid: Int, text: String, paste: Boolean = false): ByteArray {
        val t = text.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(9 + t.size).put((if (paste) OP_PASTE else OP_COMMIT).toByte()).putInt(sid).putInt(t.size).put(t).array()
    }
    fun delete(sid: Int, before: Int, after: Int): ByteArray =
        ByteBuffer.allocate(9).put(OP_DELETE.toByte()).putInt(sid).putShort(before.toShort()).putShort(after.toShort()).array()
    fun key(sid: Int, keyCode: Int, meta: Int): ByteArray =
        ByteBuffer.allocate(11).put(OP_KEY.toByte()).putInt(sid).putShort(keyCode.toShort()).putInt(meta).array()
    fun action(sid: Int): ByteArray = ByteBuffer.allocate(5).put(OP_ACTION.toByte()).putInt(sid).array()
    fun compose(sid: Int, text: String): ByteArray {
        val t = text.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(9 + t.size).put(OP_COMPOSE.toByte()).putInt(sid).putInt(t.size).put(t).array()
    }
    fun finish(sid: Int): ByteArray = ByteBuffer.allocate(5).put(OP_FINISH.toByte()).putInt(sid).array()
    fun hide(sid: Int): ByteArray = ByteBuffer.allocate(5).put(OP_HIDE.toByte()).putInt(sid).array()

    /**
     * ACTION(Enter) 을 어떻게 할지(LatinIME 과 같은 규칙): 여러 줄 칸이거나 동작이 없거나 NO_ENTER_ACTION 이면 Enter 키,
     * 아니면 그 칸의 동작(performEditorAction). 돌려주는 값이 null 이면 Enter 키.
     */
    fun editorAction(inputType: Int, imeOptions: Int): Int? {
        val multiLine = inputType and 0x0000000f == 0x00000001 /* TYPE_CLASS_TEXT */ && inputType and 0x00020000 /* MULTI_LINE */ != 0
        val action = imeOptions and 0x000000ff /* IME_MASK_ACTION */
        val noEnter = imeOptions and 0x40000000 /* IME_FLAG_NO_ENTER_ACTION */ != 0
        return if (multiLine || noEnter || action == 0 /* UNSPECIFIED */ || action == 1 /* NONE */) null else action
    }

    /** STATE 한 줄의 kind(글은 없다). password 면 로그에 글자 수도 남기지 않는다. */
    fun kind(inputType: Int): String {
        val cls = inputType and 0x0000000f
        val variation = inputType and 0x00000ff0
        return when (cls) {
            0 -> "none"
            2 -> if (variation == 0x10 /* NUMBER_PASSWORD */) "password" else if (inputType and 0x2000 != 0) "decimal" else "number"
            3 -> "phone"
            4 -> "datetime"
            1 -> when (variation) {
                0x80, 0x90, 0xe0 -> "password" // PASSWORD, VISIBLE_PASSWORD, WEB_PASSWORD
                0x20, 0xd0 -> "email"
                0x10 -> "uri"
                else -> if (inputType and 0x00020000 != 0) "multiline" else "text"
            }
            else -> "text"
        }
    }
}
