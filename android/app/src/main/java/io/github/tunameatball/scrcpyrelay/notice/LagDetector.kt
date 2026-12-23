package io.github.tunameatball.scrcpyrelay.notice

/**
 * 영상이 늦게 오고 있는지(안드로이드 없이 시험한다, LagDetectorTest).
 * 프레임마다 d = 도착 ms − pts ms. 두 시계의 차이는 늘 같으므로, 지난 60초 가운데 가장 작은 d 를 "늦지 않은 때" 로 본다.
 * 밀림 = 최근 2초 d 의 중앙값 − 그 값. 한두 프레임이 늦은 것은 세지 않는다.
 * [ON_MS](0.3초, 누른 것과 화면이 어긋나 보이기 시작하는 만큼)를 [HOLD_MS] 동안 넘으면 한 번 알리고, [OFF_MS] 아래로 [HOLD_MS] 이어지면 끝난 것으로 본다.
 * 붙을 때와 다시 맞출 때는 기억한 GOP(지난 pts)를 한꺼번에 받아 밀림처럼 보이므로 [SETTLE_MS] 동안 재지 않는다.
 */
class LagDetector {
    private class At(val ms: Long, val d: Double)

    private val recent = ArrayDeque<At>()
    /** 1초마다 가장 작은 d(지난 [BASE_MS]). */
    private val base = ArrayDeque<At>()
    private var settleUntil = -1L
    private var lastPtsUs = Long.MIN_VALUE
    private var lastEvalMs = 0L
    private var since = -1L
    var lagging = false; private set

    /** 밀림이 시작된 때면 그 크기(ms), 아니면 null. */
    fun onFrame(ptsUs: Long, nowMs: Long): Double? {
        if (settleUntil < 0 || ptsUs < lastPtsUs) { settleUntil = nowMs + SETTLE_MS; recent.clear(); since = -1 }
        lastPtsUs = ptsUs
        if (nowMs < settleUntil) return null
        val d = nowMs - ptsUs / 1000.0
        recent.addLast(At(nowMs, d))
        while (nowMs - recent.first().ms > WINDOW_MS) recent.removeFirst()
        val b = base.lastOrNull()
        if (b == null || nowMs - b.ms >= 1_000) base.addLast(At(nowMs, d))
        else if (d < b.d) { base.removeLast(); base.addLast(At(b.ms, d)) }
        while (nowMs - base.first().ms > BASE_MS) base.removeFirst()
        if (nowMs - lastEvalMs < EVAL_MS) return null
        lastEvalMs = nowMs
        val sorted = recent.map { it.d }.sorted()
        val lag = sorted[sorted.size / 2] - base.minOf { it.d }
        if (if (lagging) lag < OFF_MS else lag > ON_MS) {
            if (since < 0) since = nowMs
            if (nowMs - since >= HOLD_MS) { since = -1; lagging = !lagging; if (lagging) return lag }
        } else since = -1
        return null
    }

    companion object {
        const val ON_MS = 300.0
        const val OFF_MS = 150.0
        const val HOLD_MS = 2_000L
        const val WINDOW_MS = 2_000L
        const val BASE_MS = 60_000L
        const val SETTLE_MS = 5_000L
        private const val EVAL_MS = 250L
    }
}
