package io.github.tunameatball.scrcpyrelay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.accessibility.AccessibilityManager
import android.widget.TextView

/** 상태 알림 알약. 터치를 받지 않아 같은 자리의 터치는 그대로 아래 영상으로 간다. */
@SuppressLint("ViewConstructor")
class StatusNotice(ctx: Context) : TextView(ctx) {
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ctx.getColor(R.color.notice_warn) }
    private var warn = false
    private val fadeOut = Runnable { fade(0f, FADE_OUT_MS) { visibility = GONE } }

    init {
        textSize = 13f
        setTextColor(ctx.getColor(R.color.tile_text))
        background = GradientDrawable().apply { setColor(ctx.getColor(R.color.chip)); cornerRadius = dp(16f) }
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = GONE
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    /** 화면에 두는 시간. 접근성 설정에서 알림을 더 오래 보게 해 두었으면 그만큼. */
    fun holdMs(): Long = context.getSystemService(AccessibilityManager::class.java)
        .getRecommendedTimeoutMillis(HOLD_MS, AccessibilityManager.FLAG_CONTENT_TEXT).toLong()

    fun show(text: CharSequence, warn: Boolean, holdMs: Long) {
        removeCallbacks(fadeOut)
        this.warn = warn
        val side = dp(14f).toInt()
        setPaddingRelative(if (warn) side + dp(14f).toInt() else side, dp(6f).toInt(), side, dp(6f).toInt())
        if (visibility != VISIBLE) { alpha = 0f; visibility = VISIBLE }
        this.text = text
        fade(1f, FADE_IN_MS) {}
        postDelayed(fadeOut, holdMs)
    }

    private fun fade(to: Float, ms: Long, end: () -> Unit) {
        animate().cancel()
        animate().alpha(to).setDuration(if (ValueAnimator.areAnimatorsEnabled()) ms else 0).withEndAction(end).start()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!warn) return
        val x = dp(16f)
        canvas.drawCircle(if (layoutDirection == LAYOUT_DIRECTION_RTL) width - x else x, height / 2f, dp(4f), dot)
    }

    override fun dispatchTouchEvent(event: MotionEvent?) = false

    private companion object {
        const val HOLD_MS = 3_000
        const val FADE_IN_MS = 150L
        const val FADE_OUT_MS = 400L
    }
}
