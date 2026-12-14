package io.github.tunameatball.scrcpyrelay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 보기 화면 메뉴 1단계(0.4.0): 세 손가락 더블탭으로 열면 바로 보이는 가벼운 막대. 화면 아래 가운데, 화면을 크게 가리지 않는다.
 * [뒤로] [홈] [최근 앱] [키보드](1.0.0) | [설정] [끊기]. 조작 단추는 눌러도 막대가 닫히지 않는다(뒤로를 여러 번 누르는 일이 많다).
 * [끊기] 는 한 번 누르면 "한 번 더 누르면 끊어요" 로 바뀌고 [CONFIRM_MS] 안에 다시 눌러야 끊는다.
 */
class ViewerQuickBar(private val context: Context, private val listener: Listener, private val tonal: Boolean = false) {
    interface Listener {
        fun back()
        fun home()
        fun recents()
        /** 폰 키보드로 글자 넣기(1.0.0). 막대를 닫고 아래 입력칸을 연다. */
        fun keyboard()
        fun openSettings()
        fun disconnect()
        /** 막대를 만졌다(저절로 숨기 시간을 다시 센다). */
        fun touched()
    }

    private var disconnectLabel: TextView? = null
    private val tiles = mutableListOf<View>()
    private var disconnectTile: View? = null
    var confirming = false; private set
    private val resetConfirm = Runnable { setConfirming(false) }

    fun build(): View {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            // 불투명: 원격 화면 글자가 막대 아이콘·글 사이로 비치지 않게(0.4.0).
            background = rounded(0xFF111316.toInt(), dp(28).toFloat())
            elevation = dp(8).toFloat()
            isClickable = true // 막대 안 빈 곳 누름이 Redroid 로 새지 않게
        }
        bar.addView(tile(R.drawable.ic_back, R.string.menu_back, R.string.menu_back_desc) { listener.back() })
        bar.addView(tile(R.drawable.ic_home, R.string.menu_home, R.string.menu_home_desc) { listener.home() })
        bar.addView(tile(R.drawable.ic_recents, R.string.menu_recents, R.string.menu_recents_desc) { listener.recents() })
        bar.addView(tile(R.drawable.ic_keyboard, R.string.menu_keyboard, R.string.menu_keyboard_desc) { listener.keyboard() })
        bar.addView(View(context).apply { setBackgroundColor(0x33FFFFFF) }, LinearLayout.LayoutParams(dp(1), dp(40)).apply { setMargins(dp(8), 0, dp(8), 0) })
        // [설정] 은 채우지 않는다(채우면 고른 상태처럼 보였다, 0.4.0 시안). 채움은 [끊기] 에만.
        bar.addView(tile(R.drawable.ic_settings, R.string.bar_settings, R.string.bar_settings_desc) { listener.openSettings() })
        val d = tile(R.drawable.ic_disconnect, R.string.bar_disconnect, R.string.menu_disconnect_desc, danger = true, filled = tonal) {
            if (confirming) { setConfirming(false); listener.disconnect() } else setConfirming(true)
        }
        disconnectTile = d
        disconnectLabel = ((d as LinearLayout).getChildAt(1) as TextView).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        bar.addView(d)
        return bar
    }

    /**
     * 막대를 [availablePx] 폭에 맞춘다(1.0.0: 단추 6개). 세로 폰(약 390dp)에서도 [끊기] 까지 보이게 단추 폭을 72dp 에서 52dp 까지 줄인다.
     * 열 때마다 부른다(영상 방향을 따라 화면이 돌 수 있다).
     */
    fun fit(availablePx: Int) {
        if (tiles.isEmpty() || availablePx <= 0) return
        val fixed = dp(16) + dp(17) + tiles.size * dp(4)
        val w = ((availablePx - fixed) / tiles.size).coerceIn(dp(52), dp(72))
        val pad = if (w < dp(64)) dp(2) else dp(8)
        for (t in tiles) { t.minimumWidth = w; t.setPadding(pad, dp(4), pad, dp(4)) }
    }

    /** [끊기] 확인 상태(2초). 막대 안에서 글이 바뀌고 TalkBack 이 읽는다. */
    fun setConfirming(on: Boolean) {
        confirming = on
        val label = disconnectLabel ?: return
        label.setText(if (on) R.string.bar_disconnect_confirm else R.string.bar_disconnect)
        disconnectTile?.isSelected = on
        disconnectTile?.removeCallbacks(resetConfirm)
        // 바뀐 글은 라이브 영역이라 TalkBack 이 읽는다.
        if (on) disconnectTile?.postDelayed(resetConfirm, CONFIRM_MS)
    }

    /** [filled] 면 둥근 채움 바탕(다듬은 판: 설정·끊기를 조작 단추와 구분). */
    private fun tile(icon: Int, label: Int, description: Int, danger: Boolean = false, filled: Boolean = false, onClick: () -> Unit): View {
        val fg = color(if (danger) R.color.danger else R.color.tile_text)
        return LinearLayout(context).also { tiles += it }.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumWidth = dp(72)
            minimumHeight = dp(56)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            val shape = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_selected), rounded(color(R.color.danger_tile_pressed), dp(20).toFloat()))
                addState(intArrayOf(), rounded(if (!filled) 0x00000000 else color(if (danger) R.color.danger_tile else R.color.tile), dp(20).toFloat()))
            }
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, rounded(0xFFFFFFFF.toInt(), dp(20).toFloat()))
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(description)
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener.touched()
                onClick()
            }
            addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(fg)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(TextView(context).apply {
                setText(label); setTextColor(fg); textSize = 12f; gravity = Gravity.CENTER; maxLines = 1
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(2), 0, dp(2), 0) }
        }
    }

    private fun rounded(c: Int, r: Float) = GradientDrawable().apply { setColor(c); cornerRadius = r }
    private fun color(id: Int) = context.getColor(id)
    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    companion object {
        const val CONFIRM_MS = 2_000L
        /** 손대지 않으면 막대가 저절로 숨는 시간. 뒤로를 몇 번 누르고 화면을 보는 시간을 넉넉히. */
        const val AUTO_HIDE_MS = 5_000L
    }
}
