package io.github.tunameatball.scrcpyrelay

import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceView
import io.github.tunameatball.scrcpyrelay.scrcpy.ControlWriter

/**
 * 영상 위 터치 길(0.3.2 에서 ViewerActivity 에서 나눔, 코드는 그대로): 손가락을 영상 좌표로 바꿔 Redroid 로 보내고,
 * 세 손가락 더블탭이면 메뉴를 연다. 손가락이 셋 이상 닿은 터치는 끝날 때까지 보내지 않고, 셋째가 닿기 전에 보낸 손가락은
 * CANCEL·UP 으로 거둔다. 좌표는 로그에 남기지 않는다.
 */
class TouchRouter(
    private val videoSize: () -> Pair<Int, Int>,
    private val surface: () -> SurfaceView,
    private val touchTimes: () -> ArrayDeque<Long>,
    private val send: (action: (ControlWriter) -> Unit) -> Unit,
    private val onMenu: () -> Unit,
) {
    // 세 손가락 더블탭 감지
    private var tripleGesture = false      // 이번 터치에 손가락이 셋 이상 닿았다 → Redroid 로 보내지 않는다
    private var tripleStartAt = 0L
    private var tripleMoved = false
    private val downX = HashMap<Int, Float>()
    private val downY = HashMap<Int, Float>()
    private var lastTripleTapAt = 0L
    /** 이번 세 손가락 터치가 시작될 때 거둔(이미 Redroid 로 보낸) 손가락 수. */
    private var tripleCancelledN = 0

    fun onVideoTouch(e: MotionEvent) {
        if (handleTripleTap(e)) return
        val (vw, vh) = videoSize()
        val surfaceView = surface()
        if (vw <= 0 || vh <= 0 || surfaceView.width <= 0) return
        val sx = vw.toFloat() / surfaceView.width
        val sy = vh.toFloat() / surfaceView.height
        fun send(action: Int, i: Int, pressure: Float) {
            val x = (e.getX(i) * sx).toInt().coerceIn(0, vw - 1)
            val y = (e.getY(i) * sy).toInt().coerceIn(0, vh - 1)
            val id = e.getPointerId(i).toLong()
            if (action != MotionEvent.ACTION_MOVE) Log.d(TAG, "터치 action=$action id=$id 손가락 ${e.pointerCount}") // 좌표는 남기지 않는다
            if (action == MotionEvent.ACTION_DOWN) synchronized(touchTimes()) {
                val t = android.os.SystemClock.elapsedRealtimeNanos()
                touchTimes().addLast(t)
                while (touchTimes().isNotEmpty() && t - touchTimes().first() > 2_000_000_000L) touchTimes().removeFirst()
            }
            send { it.touch(action, id, x, y, vw, vh, pressure) }
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> send(MotionEvent.ACTION_DOWN, e.actionIndex, 1f)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> send(MotionEvent.ACTION_UP, e.actionIndex, 0f)
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) send(MotionEvent.ACTION_MOVE, i, 1f)
            MotionEvent.ACTION_CANCEL -> for (i in 0 until e.pointerCount) send(MotionEvent.ACTION_UP, i, 0f)
        }
    }

    /**
     * 세 손가락 더블탭이면 메뉴를 연다. 손가락이 셋 이상 닿은 터치는 끝날 때까지 Redroid 로 보내지 않는다.
     * true 를 돌려주면 이 이벤트를 Redroid 로 보내지 않는다.
     */
    private fun handleTripleTap(e: MotionEvent): Boolean {
        val i = e.actionIndex
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tripleGesture = false
                tripleMoved = false
                downX.clear(); downY.clear()
                downX[e.getPointerId(0)] = e.getX(0); downY[e.getPointerId(0)] = e.getY(0)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                downX[e.getPointerId(i)] = e.getX(i); downY[e.getPointerId(i)] = e.getY(i)
                if (!tripleGesture && e.pointerCount >= 3) {
                    tripleGesture = true
                    tripleStartAt = e.downTime
                    tripleCancelledN = cancelForwardedPointers(e)
                }
            }
        }
        if (!tripleGesture) return false
        if (e.actionMasked == MotionEvent.ACTION_MOVE) {
            val slop = (ViewerActivity.TRIPLE_TAP_SLOP_DP * surface().resources.displayMetrics.density).toInt()
            for (k in 0 until e.pointerCount) {
                val id = e.getPointerId(k)
                val x0 = downX[id] ?: continue
                val y0 = downY[id] ?: continue
                if (Math.hypot((e.getX(k) - x0).toDouble(), (e.getY(k) - y0).toDouble()) > slop) tripleMoved = true
            }
        }
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            val isTap = e.actionMasked == MotionEvent.ACTION_UP && !tripleMoved &&
                e.eventTime - tripleStartAt <= ViewerActivity.TRIPLE_TAP_MAX_MS
            tripleGesture = false
            // 세 손가락 손짓의 결과(좌표 없음): Redroid 에 닿은 손가락을 거뒀는지(cancelled_n)와 메뉴가 열렸는지를 남긴다.
            val gapMs = if (lastTripleTapAt == 0L) -1L else e.eventTime - lastTripleTapAt
            val ms = e.eventTime - tripleStartAt
            io.github.tunameatball.scrcpyrelay.log.AppLog.i("Gesture", "triple taps=${if (lastTripleTapAt == 0L) 1 else 2} ms=$ms moved=${if (tripleMoved) 1 else 0} " +
                "cancelled_n=$tripleCancelledN result=${tripleResult(e.actionMasked == MotionEvent.ACTION_CANCEL, tripleMoved, ms, gapMs)} " +
                "gap_ms=${if (gapMs >= 0) gapMs else "-"}")
            if (isTap) {
                if (e.eventTime - lastTripleTapAt <= ViewerActivity.TRIPLE_DOUBLE_TAP_GAP_MS) {
                    lastTripleTapAt = 0L
                    surface().performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                    onMenu()
                } else {
                    lastTripleTapAt = e.eventTime
                }
            } else {
                lastTripleTapAt = 0L
            }
        }
        return true
    }

    /**
     * 세 번째 손가락이 닿기 전에 Redroid 로 보낸 손가락(보통 둘)을 거둔다. UP 을 보내면 앱에는 탭이 되므로 CANCEL 을 보낸다.
     * scrcpy 서버는 CANCEL 에서 손가락을 '뗀 것'으로 치지 않아(PointersState) 이어서 UP 도 보내 서버 쪽 상태를 비운다.
     * 취소된 터치 뒤의 UP 은 안드로이드 입력 디스패처가 버린다.
     */
    private fun cancelForwardedPointers(e: MotionEvent): Int {
        val (vw, vh) = videoSize()
        val surfaceView = surface()
        if (vw <= 0 || vh <= 0 || surfaceView.width <= 0) return 0
        val forwarded = (0 until e.pointerCount).filter { it != e.actionIndex }
        val points = forwarded.map { k ->
            Triple(
                e.getPointerId(k).toLong(),
                (e.getX(k) * vw / surfaceView.width).toInt().coerceIn(0, vw - 1),
                (e.getY(k) * vh / surfaceView.height).toInt().coerceIn(0, vh - 1),
            )
        }
        send { w ->
            points.firstOrNull()?.let { (id, x, y) -> w.touch(MotionEvent.ACTION_CANCEL, id, x, y, vw, vh, 0f) }
            points.forEach { (id, x, y) -> w.touch(MotionEvent.ACTION_UP, id, x, y, vw, vh, 0f) }
        }
        Log.d(TAG, "세 손가락: 보낸 손가락 ${points.size}개를 취소")
        return points.size
    }

    companion object {
        private const val TAG = "RV.Viewer"

        /**
         * 세 손가락 터치 한 번의 결과(안드로이드 없이 시험): menu(둘째 탭이 제때 — 메뉴 열림), first(첫 탭, 둘째를 기다림),
         * timeout(탭이 너무 길었거나 둘째 탭이 늦음 — 늦은 탭은 새 첫 탭이 된다), ignored(취소·움직임). [gapMs] 는 앞 탭 뒤(없으면 음수).
         */
        fun tripleResult(cancelled: Boolean, moved: Boolean, tapMs: Long, gapMs: Long): String = when {
            cancelled || moved -> "ignored"
            tapMs > ViewerActivity.TRIPLE_TAP_MAX_MS -> "timeout"
            gapMs < 0 -> "first"
            gapMs <= ViewerActivity.TRIPLE_DOUBLE_TAP_GAP_MS -> "menu"
            else -> "timeout"
        }
    }
}
