package io.github.tunameatball.scrcpyrelay.stats

/**
 * 늦게 붙은 시청자의 따라잡기(0.6.0). 중계기는 붙을 때 마지막 키프레임부터의 GOP(최대 2.5초 지난 장면)를 먼저 보낸다.
 * 디코더가 그것을 빨리 풀고(render=latest 면 화면엔 최신 것만) 들어온 것 중 가장 새 프레임과 두 프레임(34ms) 안으로 붙으면 따라잡은 것이다.
 * 결과는 첫 출력부터 따라잡기까지의 시간·출력 수, 그 사이 출력이 지난 pts 폭(span — 중계기 STATS 의 gop_ms 와 견준다).
 * 망이 느리면(LTE 로 GOP 를 받는 중) "들어온 것" 이 늦으니 span 이 gop_ms 보다 짧을 수 있다. 그 구간의 net·delay 칸과 함께 본다.
 */
class GopCatchup(private val closeUs: Long = 34_000) {
    data class Result(val ms: Long, val frames: Int, val spanMs: Long, val backlogMaxMs: Long)

    private var newestInUs = Long.MIN_VALUE
    private var firstOutNs = -1L
    private var firstOutUs = 0L
    private var outs = 0
    private var backlogMaxUs = 0L
    var result: Result? = null
        private set

    @Synchronized fun onInput(ptsUs: Long) { if (ptsUs > newestInUs) newestInUs = ptsUs }

    /** 출력 하나(render=latest 로 버린 것도 [count] 로 센다). 따라잡은 그 출력에서 결과를 내고, 그 뒤로는 null. */
    @Synchronized fun onOutput(ptsUs: Long, nowNs: Long, count: Int = 1): Result? {
        if (result != null) return null
        if (firstOutNs < 0) { firstOutNs = nowNs; firstOutUs = ptsUs }
        outs += count
        val behind = newestInUs - ptsUs
        if (behind > backlogMaxUs) backlogMaxUs = behind
        if (behind > closeUs) return null
        return Result((nowNs - firstOutNs) / 1_000_000, outs, (ptsUs - firstOutUs) / 1000, backlogMaxUs / 1000).also { result = it }
    }

    /** 새 영상(세션 메타)이면 처음부터. */
    @Synchronized fun reset() {
        newestInUs = Long.MIN_VALUE; firstOutNs = -1; firstOutUs = 0; outs = 0; backlogMaxUs = 0; result = null
    }
}
