package io.github.tunameatball.scrcpyrelay.stats

/**
 * 늦게 붙은 시청자의 따라잡기. 중계기는 붙을 때 마지막 키프레임부터의 GOP(최대 키 간격만큼 지난 장면)를 먼저 보낸다.
 * 디코더가 그것을 빨리 풀고 들어온 것 중 가장 새 프레임과 두 프레임(34ms) 안으로 붙으면 따라잡은 것이다.
 * 결과는 첫 출력부터 따라잡기까지의 시간·출력 수, 그 사이 출력이 지난 pts 폭(span — 중계기 STATS 의 gop_ms 와 견준다), 가장 많이 밀렸던 양.
 * 로그 줄: `Decoder catchup ms= frames= span_ms= backlog_max_ms= skip_n= why=`.
 *
 * 처음 붙을 때 그리기(웹 catchup.ts 와 같은 규칙. protocol/PROTOCOL.md "Late-join catch-up", 시험 값 protocol/catchup_vectors.json):
 * 중계기는 GOP 를 한꺼번에가 아니라 실시간보다 빠르게 나눠 보낸다. 다 그리면 빨리감기처럼 보이고, "가장 새 입력과 가까움" 만으로는
 * GOP 를 받는 중인지 모른다 — 받은 pts 가 벽시계보다 빨리 느는지(받는 빠르기)를 함께 본다. [draw] 가 디코더 출력마다 정한다:
 *   1. 첫 출력(GOP 의 키)은 그린다 — 첫 화면을 늦추지 않는다.
 *   2. 받는 빠르기(최근 [FAST_WIN_MS] 안 입력의 pts 폭 ÷ 지난 시간)가 [FAST_RATIO] 를 넘거나(GOP 를 받는 중), 가장 새 입력보다 closeUs
 *      넘게 뒤인 출력은 디코드만, 그리지 않는다(skip_n). 창이 FAST_WIN_MS/2 보다 짧으면 받는 중으로 본다.
 *   3. 둘 다 아니게 된 출력부터 그린다(why=done). 첫 출력에서 maxSkipMs 가 지나면 그만 거르고 그린다(why=timeout).
 *   4. 거른 출력은 마지막 하나를 붙들어 둔다([CatchupOutputs]). 따라잡기 전에 입력도 출력도 [IDLE_MS] 동안 없으면 그것을 그린다([idle]).
 *      화면이 멈춰 있으면 출력이 더 오지 않아 2·3 만으로는 첫 키(지난 장면)가 그대로 남는다. 따라잡기는 끝내지 않는다: GOP 중간에 망이 멈춘 것일 수 있다.
 * 값의 까닭은 PROTOCOL.md 에 있다. [io.github.tunameatball.scrcpyrelay.CatchUpRender](다시 맞추기)는 닿을 pts 를 미리 알아야 해서 여기 쓰지 못한다:
 * 처음 붙을 때는 GOP 가 어디까지인지 모른다.
 * 시각은 ms(소수 가능). 디코더는 elapsedRealtimeNanos / 1e6 을 준다.
 */
class GopCatchup(private val closeUs: Long = 34_000, private val maxSkipMs: Double = 5_000.0) {
    data class Result(val ms: Long, val frames: Int, val spanMs: Long, val backlogMaxMs: Long)

    private var newestInUs = Long.MIN_VALUE
    private var firstOutMs = -1.0
    private var firstOutUs = 0L
    private var outs = 0
    private var backlogMaxUs = 0L
    /** 최근 입력(받은 때 ms, pts us) — 받는 빠르기. */
    private val insMs = ArrayDeque<Double>()
    private val insUs = ArrayDeque<Long>()
    private var fresh = false
    /** 마지막 입력·출력의 때(쉼 재기). */
    private var lastMs = 0.0
    /** 거른 뒤 아직 아무것도 그리지 않았다(붙든 출력이 화면보다 새것이다). */
    private var skipped = false

    var result: Result? = null
        private set
    /** 처음 붙을 때 그리지 않은 출력 수. */
    var skipN = 0
        private set
    /** 따라잡기를 끝낸 까닭: done | timeout. 끝나기 전은 "". */
    var why = ""
        private set

    /** 받은 입력. [nowMs] 를 주면 받는 빠르기와 쉼([idle])에도 센다. */
    @Synchronized fun onInput(ptsUs: Long, nowMs: Double = -1.0) {
        if (ptsUs > newestInUs) newestInUs = ptsUs
        if (nowMs >= 0) lastMs = nowMs
        if (nowMs >= 0 && result == null) {
            insMs.addLast(nowMs); insUs.addLast(ptsUs)
            if (insMs.size > 256) { insMs.removeFirst(); insUs.removeFirst() }
        }
    }

    private fun fast(nowMs: Double): Boolean {
        while (insMs.isNotEmpty() && nowMs - insMs.first() > FAST_WIN_MS) { insMs.removeFirst(); insUs.removeFirst() }
        if (insMs.isEmpty()) return false
        val span = nowMs - insMs.first()
        return span < FAST_WIN_MS / 2 || (insUs.last() - insUs.first()) / 1000.0 > FAST_RATIO * span
    }

    private fun finish(ptsUs: Long, nowMs: Double, why: String) {
        this.why = why
        result = Result((nowMs - firstOutMs).toLong(), outs, (ptsUs - firstOutUs) / 1000, backlogMaxUs / 1000)
        insMs.clear(); insUs.clear()
        fresh = true
    }

    /** 출력 하나를 세고 그릴지 정한다(위 규칙). [count] 는 render=latest 로 함께 버린 출력까지. 따라잡기가 끝난 뒤는 늘 true. */
    @Synchronized fun draw(ptsUs: Long, nowMs: Double, count: Int = 1): Boolean {
        lastMs = nowMs
        skipped = !decide(ptsUs, nowMs, count)
        if (skipped) skipN++
        return !skipped
    }

    /** 새 입력·출력이 없는 동안 되풀이해 부른다. true 면 붙든 마지막 출력을 지금 그린다(한 번만. 그렸으니 skip_n 에서 뺀다). */
    @Synchronized fun idle(nowMs: Double): Boolean {
        if (result != null || !skipped || nowMs - lastMs < IDLE_MS) return false
        skipped = false
        skipN--
        return true
    }

    /** 거른 마지막 출력을 아직 붙들고 있어야 하는가. [reset] 뒤에는 false(앞 영상의 것은 그리지 않는다). */
    val holding: Boolean @Synchronized get() = skipped

    private fun decide(ptsUs: Long, nowMs: Double, count: Int): Boolean {
        if (result != null) return true
        val first = firstOutMs < 0
        if (first) { firstOutMs = nowMs; firstOutUs = ptsUs }
        outs += count
        val behind = newestInUs - ptsUs
        if (behind > backlogMaxUs) backlogMaxUs = behind
        if (behind <= closeUs && !fast(nowMs)) { finish(ptsUs, nowMs, "done"); return true }
        if (first) return true
        if (nowMs - firstOutMs < maxSkipMs) return false
        finish(ptsUs, nowMs, "timeout")
        return true
    }

    /** [draw] 가 이번에 낸 결과(한 번만). */
    @Synchronized fun takeResult(): Result? = if (fresh) { fresh = false; result } else null

    /** 새 영상(세션 메타)이면 처음부터. */
    @Synchronized fun reset() {
        newestInUs = Long.MIN_VALUE; firstOutMs = -1.0; firstOutUs = 0; outs = 0; backlogMaxUs = 0; result = null
        skipN = 0; why = ""; insMs.clear(); insUs.clear(); fresh = false
        lastMs = 0.0; skipped = false
    }

    companion object {
        const val FAST_WIN_MS = 400.0
        const val FAST_RATIO = 1.2
        const val IDLE_MS = 80.0
    }
}
