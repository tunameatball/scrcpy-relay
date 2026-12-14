package io.github.tunameatball.scrcpyrelay.input

import android.content.SharedPreferences

/**
 * "치는 중인 글자 바로 보이기" 저장값. 1.0.7 부터 저장값이 없으면 켬(실기기에서 써 보니 겹침 없이 깔끔했다),
 * 사용자가 끄거나 켠 값은 그대로.
 */
object ComposePref {
    const val KEY = "ime_compose"
    const val DEFAULT = true

    fun on(p: SharedPreferences): Boolean = p.getBoolean(KEY, DEFAULT)
    fun set(p: SharedPreferences, on: Boolean) { p.edit().putBoolean(KEY, on).apply() }
}
