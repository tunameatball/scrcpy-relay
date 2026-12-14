package io.github.tunameatball.scrcpyrelay.scrcpy

import okio.Buffer

/**
 * 앱 → 서버 조작 메시지 (control/ControlMessageReader.java). 여러 스레드에서 불러도 되게 묶어서 보낸다.
 * [out] 은 메시지 하나를 길로 보낸다(tcp-adb 는 adb 스트림, 중계기는 CTRL 틀).
 */
class ControlWriter(private val out: (Buffer) -> Unit) {

    @Synchronized
    private fun send(build: Buffer.() -> Unit) {
        out(Buffer().apply(build))
    }

    /** 터치 (type 2), 32바이트. x, y 와 screenW/H 는 지금 영상 크기 기준. */
    fun touch(action: Int, pointerId: Long, x: Int, y: Int, screenW: Int, screenH: Int, pressure: Float) = send {
        writeByte(2)
        writeByte(action)
        writeLong(pointerId)
        writeInt(x)
        writeInt(y)
        writeShort(screenW)
        writeShort(screenH)
        writeShort(toU16FixedPoint(pressure))
        writeInt(0) // actionButton
        writeInt(0) // buttons
    }

    /** 키 (type 0), 14바이트. action 0 = down, 1 = up. */
    fun key(action: Int, keycode: Int) = send {
        writeByte(0)
        writeByte(action)
        writeInt(keycode)
        writeInt(0) // repeat
        writeInt(0) // metaState
    }

    /** 키 (type 0), 메타 상태와 함께(키보드 입력, 1.0.0). */
    fun key(action: Int, keycode: Int, meta: Int) = send {
        writeByte(0)
        writeByte(action)
        writeInt(keycode)
        writeInt(0) // repeat
        writeInt(meta)
    }

    fun keyPress(keycode: Int) {
        key(0, keycode)
        key(1, keycode)
    }

    /** 글 넣기 (type 1 INJECT_TEXT): u32 길이 · UTF-8. ASCII 인쇄 글자만 쓴다(그 밖은 [clipboard]). 300바이트 넘으면 서버가 자른다. */
    fun injectText(text: String) = send { writeAll(Control.text(text)) }

    /** 클립보드 (type 9 SET_CLIPBOARD), paste=1 이면 기기가 붙여넣기(KEYCODE_PASTE)까지 한다. sequence 0 = 답 없음. */
    fun clipboard(text: String, paste: Boolean = true) = send { writeAll(Control.clipboard(text, paste)) }

    /** 뒤로/화면 켜기 (type 4). */
    fun back() {
        send { writeByte(4); writeByte(0) }
        send { writeByte(4); writeByte(1) }
    }

    /**
     * 영상 다시 시작 (type 17). 키프레임부터 다시 온다. 앱은 쓰지 않는다: Redroid 인코더에서는 화면이 멈춘다(0.2.0 시험).
     * 실서버 시험(LiveServerTest)만 부른다.
     */
    fun resetVideo() = send { writeByte(17) }

    companion object {
        const val KEYCODE_HOME = 3
        const val KEYCODE_APP_SWITCH = 187

        fun toU16FixedPoint(f: Float): Int = when {
            f >= 1f -> 0xffff
            f <= 0f -> 0
            else -> (f * 65536f).toInt() and 0xffff
        }
    }
}
