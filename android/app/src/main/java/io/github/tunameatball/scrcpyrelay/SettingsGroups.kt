package io.github.tunameatball.scrcpyrelay

import android.widget.LinearLayout

/**
 * 설정 목록 묶음 그릇(0.4.0 다듬은 판, One UI 설정처럼): 묶음 제목(tag=section) 아래 줄들을 둥근 그릇(settings_group_bg) 안으로 옮긴다.
 * tag=after_group 인 뷰는 그릇 밖(묶음 아래 설명). 칸 id 와 순서는 그대로라 붙은 코드(Section 들)는 모른다.
 */
object SettingsGroups {
    fun regroup(col: LinearLayout) {
        val ctx = col.context
        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        val kids = (0 until col.childCount).map { col.getChildAt(it) }
        col.removeAllViews()
        var box: LinearLayout? = null
        for (v in kids) {
            when (v.tag) {
                "section" -> {
                    col.addView(v)
                    box = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundResource(R.drawable.settings_group_bg)
                        setPadding(pad, pad / 2, pad, pad / 2)
                    }
                    col.addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                }
                "after_group" -> { col.addView(v); box = null }
                else -> (box ?: col).addView(v)
            }
        }
    }

}
