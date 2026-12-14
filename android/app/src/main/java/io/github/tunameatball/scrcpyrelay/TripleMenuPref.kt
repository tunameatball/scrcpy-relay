package io.github.tunameatball.scrcpyrelay

import android.content.SharedPreferences

/**
 * "세 손가락 메뉴" 저장값(기본 켬). 켜면 세 손가락 두 번 탭으로 메뉴를 열고, 그러려고 터치 시작을 [TouchRouter.HOLD_MS] 붙잡는다.
 * 끄면 모든 터치를 바로 보내고(지연 0) 세 손가락 탭도 Redroid 로 간다. 메뉴는 뒤로 가기로 연다(ViewerActivity).
 */
object TripleMenuPref {
    const val KEY = "triple_menu"
    const val DEFAULT = true

    fun on(p: SharedPreferences): Boolean = p.getBoolean(KEY, DEFAULT)
    fun set(p: SharedPreferences, on: Boolean) { p.edit().putBoolean(KEY, on).apply() }
}

/** 세 손가락 메뉴를 바꿀 때(보는 중 시트·설정 화면 공통): 저장하고 `Config triple_menu_changed to= where=` 한 줄. */
object TripleMenuLog {
    fun change(p: SharedPreferences, on: Boolean, where: String) {
        if (TripleMenuPref.on(p) == on) return
        TripleMenuPref.set(p, on)
        io.github.tunameatball.scrcpyrelay.log.AppLog.i("Config", "triple_menu_changed to=${if (on) "on" else "off"} where=$where")
    }
}
