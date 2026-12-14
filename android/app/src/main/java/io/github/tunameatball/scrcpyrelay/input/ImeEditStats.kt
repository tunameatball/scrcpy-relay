package io.github.tunameatball.scrcpyrelay.input

import java.util.concurrent.atomic.AtomicInteger

/**
 * 키보드 칸이 내보낸 것이 어느 길로 갔나(앱 쪽). 조작 스레드가 늘리고, [KeyboardDock] 이 열 때·닫을 때의 차를
 * `Keyboard close … via_ime_n= fallback_n= compose_drop_n=` 로 남긴다. 글은 세지 않는다(횟수만).
 * - via_ime: 원격 입력기 길(IME_EDIT)로 보냄.
 * - fallback: 입력기 길로 보내려다 실패해(끊김) 예전 길(INJECT_TEXT·클립보드·키코드)로 감.
 * - compose_drop: 조합 글을 입력기 길로 못 보내 버림(입력칸 포커스 없음·끊김).
 */
object ImeEditStats {
    val viaIme = AtomicInteger()
    val fallback = AtomicInteger()
    val composeDrop = AtomicInteger()

    /** 지금 값(열 때 기준으로 잡는다). */
    data class Snap(val viaIme: Int, val fallback: Int, val composeDrop: Int)

    fun snap() = Snap(viaIme.get(), fallback.get(), composeDrop.get())

    /** [since] 뒤의 차를 로그 칸으로. */
    fun fieldsSince(since: Snap): String {
        val now = snap()
        return "via_ime_n=${now.viaIme - since.viaIme} fallback_n=${now.fallback - since.fallback} compose_drop_n=${now.composeDrop - since.composeDrop}"
    }
}
