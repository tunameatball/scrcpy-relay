package io.github.tunameatball.scrcpyrelay.input

/**
 * 친 글 한 덩어리 → 보낼 길(1.0.0 키보드 입력). 웹(web/src/input/keys.ts planText)과 같은 규칙이고, 같은 글자 표로 시험한다
 * (특수문자도 놓치지 않게):
 * - ASCII 인쇄 글자(0x20~0x7E)만이면 INJECT_TEXT, 300자씩 나눈다(서버가 300바이트에서 자른다).
 * - 하나라도 그 밖의 글자(한글·자모·이모지·전각·악센트·기호·줄바꿈·탭)가 있으면 덩어리 전체를 클립보드 붙여넣기 하나로
 *   (INJECT_TEXT 와 붙여넣기의 차례가 섞이지 않게).
 * - 줄바꿈 \r\n·\r 은 \n 으로.
 */
object TextPlan {
    sealed interface Plan
    data class Inject(val parts: List<String>) : Plan
    data class Clipboard(val text: String) : Plan

    const val INJECT_MAX = 300

    fun injectable(text: String): Boolean = text.isNotEmpty() && text.all { it.code in 0x20..0x7e }

    fun plan(text: String): Plan? {
        val t = text.replace("\r\n", "\n").replace('\r', '\n')
        if (t.isEmpty()) return null
        if (injectable(t)) return Inject(t.chunked(INJECT_MAX))
        return Clipboard(t)
    }
}
