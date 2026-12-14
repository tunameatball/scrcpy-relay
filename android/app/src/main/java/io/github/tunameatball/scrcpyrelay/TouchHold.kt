package io.github.tunameatball.scrcpyrelay

/** Redroid 로 보낼 터치 하나(영상 좌표). [action] 은 [TouchHold.DOWN]·UP·MOVE·CANCEL(MotionEvent 값과 같다). [atMs] 는 MotionEvent.eventTime. */
data class TouchEv(val action: Int, val id: Long, val x: Int, val y: Int, val pressure: Float, val atMs: Long)

/**
 * 새 터치의 시작을 [holdMs] 붙잡기. 안드로이드 없이 시험한다(TouchHoldTest).
 *
 * 세 손가락 메뉴를 열 때 셋째가 닿기 전 첫·둘째 손가락 DOWN 이 이미 Redroid 의 앱에 들어간다(`Gesture triple … cancelled_n=2`).
 * 뒤에 CANCEL 로 거둬도 Unity uGUI 는 Canceled 를 손 뗌(released)으로 다뤄 단추 위면 클릭이 되고, DOWN 이 한 일(입력창 닫힘)은 되돌리지 못한다.
 * 그래서 터치의 첫 DOWN 부터 [holdMs] 동안 보내지 않고 모은다:
 * - 그 안에 셋째 손가락이 오면 [discard] — Redroid 에 아무것도 가지 않는다.
 * - 시간이 다 되면 모은 것을 한꺼번에 보내고 이 터치의 나머지는 바로 보낸다(손가락은 아직 닿아 있다).
 * - 그 안에 마지막 손가락을 떼면(빠른 탭) 모은 것을 지금 보내고 마지막 UP 은 누른 시간만큼 뒤에 보낸다
 *   (DOWN·UP 이 한 프레임에 몰리면 앱이 탭을 놓칠 수 있다).
 * 대가: 터치 시작이 min(holdMs, 누른 시간) 늦는다. [holdMs] 가 0 이면 아무것도 붙잡지 않는다.
 */
class TouchHold(
    /** 붙잡는 시간. 터치 사이에 바꿀 수 있다(세 손가락 메뉴 끄기 → 0). 바꾼 값은 다음 [down] 부터. */
    var holdMs: Long,
    private val out: (TouchEv) -> Unit,
    private val later: (delayMs: Long, run: () -> Unit) -> Unit,
) {
    private val queue = ArrayList<TouchEv>()
    private var holding = false
    private var t0 = 0L
    private var gen = 0
    /** 빠른 탭의 마지막 UP(누른 시간만큼 뒤에 보낸다). 다음 터치가 먼저 오면 그 전에 보낸다. */
    private var tail: TouchEv? = null

    val isHolding: Boolean get() = holding

    /** 터치의 첫 손가락(ACTION_DOWN). */
    fun down(ev: TouchEv) {
        flushTail()
        gen++
        if (holdMs <= 0) { holding = false; out(ev); return }
        holding = true
        t0 = ev.atMs
        queue.clear()
        queue += ev
        val g = gen
        later(holdMs) { if (g == gen && holding) release() }
    }

    /** 첫 DOWN 뒤의 이벤트. [last] = 마지막 손가락을 뗐다(ACTION_UP). */
    fun event(ev: TouchEv, last: Boolean = false) {
        if (!holding) { flushTail(); out(ev); return }
        if (!last) { queue += ev; return }
        holding = false
        gen++
        queue.forEach(out)
        queue.clear()
        tail = ev
        val g = gen
        later((ev.atMs - t0).coerceIn(0, holdMs)) { if (g == gen) flushTail() }
    }

    /** 붙잡은 것을 버린다(세 손가락 메뉴, 시스템 취소). 버린 손가락(DOWN) 수. 붙잡고 있지 않았으면 0. */
    fun discard(): Int {
        if (!holding) return 0
        val n = queue.count { it.action == DOWN }
        holding = false
        gen++
        queue.clear()
        return n
    }

    private fun release() {
        holding = false
        gen++
        queue.forEach(out)
        queue.clear()
    }

    private fun flushTail() { tail?.let { tail = null; out(it) } }

    companion object {
        const val DOWN = 0
        const val UP = 1
        const val MOVE = 2
        const val CANCEL = 3
    }
}
