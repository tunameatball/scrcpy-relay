package io.github.tunameatball.scrcpyrelay.scrcpy

import okio.Buffer

/**
 * 글 넣기 메시지 바이트(scrcpy 5.0.1 control_msg). 웹(web/src/coords.ts textMessage·clipboardMessage)과 바이트가 같다(시험 KeyboardTextTest.messageBytesMatchWeb).
 */
object Control {
    /** type 1 INJECT_TEXT: u8 1 · u32 길이 · UTF-8. */
    fun text(text: String): Buffer {
        val b = text.encodeToByteArray()
        return Buffer().writeByte(1).writeInt(b.size).write(b)
    }

    /** type 9 SET_CLIPBOARD: u8 9 · u64 sequence(0) · u8 paste · u32 길이 · UTF-8. */
    fun clipboard(text: String, paste: Boolean): Buffer {
        val b = text.encodeToByteArray()
        return Buffer().writeByte(9).writeLong(0).writeByte(if (paste) 1 else 0).writeInt(b.size).write(b)
    }
}
