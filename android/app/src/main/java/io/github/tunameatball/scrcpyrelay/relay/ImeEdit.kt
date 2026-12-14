package io.github.tunameatball.scrcpyrelay.relay

import java.nio.ByteBuffer

/**
 * 원격 입력기 IME_EDIT payload(protocol/PROTOCOL.md "원격 입력기"): `op u8 · sid u32 · …`. RemoteIme 의 Wire.kt 와 같은 꼴
 * (protocol/vectors.json `ime_edit` 로 맞춘다). ① 은 sid 를 쓰지 않는다(0, 지금 입력칸에 넣는다).
 */
object ImeEdit {
    const val OP_COMMIT = 1
    const val OP_COMPOSE = 2
    const val OP_FINISH = 3
    const val OP_DELETE = 4
    const val OP_KEY = 5
    const val OP_ACTION = 6
    const val OP_SELECT_ALL = 7
    const val OP_PASTE = 8
    const val OP_HIDE = 9

    /** 글 하나를 몇 조각으로 나눌지(틀 상한 1MiB 보다 한참 작게). 코드 포인트 가운데서 자르지 않는다. */
    const val MAX_COMMIT_CHARS = 4000

    fun commit(text: String, sid: Int = 0, paste: Boolean = false): ByteArray {
        val t = text.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(9 + t.size).put((if (paste) OP_PASTE else OP_COMMIT).toByte()).putInt(sid).putInt(t.size).put(t).array()
    }
    fun delete(before: Int, after: Int, sid: Int = 0): ByteArray =
        ByteBuffer.allocate(9).put(OP_DELETE.toByte()).putInt(sid).putShort(before.toShort()).putShort(after.toShort()).array()
    fun key(keyCode: Int, meta: Int, sid: Int = 0): ByteArray =
        ByteBuffer.allocate(11).put(OP_KEY.toByte()).putInt(sid).putShort(keyCode.toShort()).putInt(meta).array()
    fun action(sid: Int = 0): ByteArray = ByteBuffer.allocate(5).put(OP_ACTION.toByte()).putInt(sid).array()
    /** ③ 조합: 앱 입력칸의 조합 글을 [text] 로(빈 글 = 조합 지우기). [sid] 는 지금 칸(IME_INFO 의 sid): 입력기가 낡은 sid 를 버린다. */
    fun compose(text: String, sid: Int): ByteArray {
        val t = text.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(9 + t.size).put(OP_COMPOSE.toByte()).putInt(sid).putInt(t.size).put(t).array()
    }
    fun finish(sid: Int): ByteArray = ByteBuffer.allocate(5).put(OP_FINISH.toByte()).putInt(sid).array()
    /** 사용자가 칸을 닫았다 — Redroid 입력기를 숨긴다(앱 입력창도 실제 폰처럼 닫힌다, 입력기 0.3.0~). */
    fun hide(sid: Int): ByteArray = ByteBuffer.allocate(5).put(OP_HIDE.toByte()).putInt(sid).array()

    /** 긴 글을 [MAX_COMMIT_CHARS] 코드 포인트씩. */
    fun chunks(text: String): List<String> {
        if (text.length <= MAX_COMMIT_CHARS) return listOf(text)
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            var j = minOf(text.length, i + MAX_COMMIT_CHARS)
            if (j < text.length && Character.isHighSurrogate(text[j - 1])) j--
            out += text.substring(i, j); i = j
        }
        return out
    }

    /**
     * 키보드 칸의 키(누름만, 뗌은 버린다)를 IME 편집으로: 지우기 → DELETE(1,0), 앞지우기 → DELETE(0,1), Enter → ACTION(칸의 동작 또는 Enter),
     * 그 밖(방향키·Tab·Home/End·PgUp/Dn) → KEY. null 이면 보내지 않는다(뗌).
     */
    fun fromKey(action: Int, keyCode: Int, meta: Int): ByteArray? {
        if (action != 0) return null
        return when (keyCode) {
            67 /* DEL */ -> delete(1, 0)
            112 /* FORWARD_DEL */ -> delete(0, 1)
            66 /* ENTER */, 160 /* NUMPAD_ENTER */ -> action()
            else -> key(keyCode, meta)
        }
    }
}
