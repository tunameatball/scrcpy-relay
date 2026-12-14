package io.github.tunameatball.scrcpyrelay

import android.content.Context
import android.view.View
import android.view.ViewGroup

/** 자식 하나(SurfaceView)를 영상 비율대로 가운데에 놓는다(레터박스). 터치 좌표는 자식 크기 기준으로 역변환한다. */
class AspectFrame(context: Context) : ViewGroup(context) {
    var videoWidth = 0
        private set
    var videoHeight = 0
        private set

    fun setVideoSize(w: Int, h: Int) {
        if (w == videoWidth && h == videoHeight) return
        videoWidth = w
        videoHeight = h
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val (cw, ch) = childSize(child, w, h)
            child.measure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY))
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            val x = (w - cw) / 2
            val y = (h - ch) / 2
            child.layout(x, y, x + cw, y + ch)
        }
    }

    private fun childSize(child: View, w: Int, h: Int): Pair<Int, Int> {
        if (child.layoutParams?.width == LayoutParams.MATCH_PARENT && child.tag != VIDEO_TAG) return w to h
        if (videoWidth <= 0 || videoHeight <= 0) return w to h
        val scale = minOf(w.toFloat() / videoWidth, h.toFloat() / videoHeight)
        return (videoWidth * scale).toInt() to (videoHeight * scale).toInt()
    }

    companion object {
        const val VIDEO_TAG = "video"
    }
}
