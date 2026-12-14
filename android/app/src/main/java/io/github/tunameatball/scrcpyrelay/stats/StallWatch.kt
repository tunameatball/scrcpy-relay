package io.github.tunameatball.scrcpyrelay.stats

/**
 * 영상이 완전히 멈춘 동안의 감시. 연결 고리는 다음 패킷을 기다리는 곳에서 막혀 있어, 멈춘 동안에는 Stall·Stats 를 쓰지 못했다.
 * 세션마다 1초 감시가 마지막 패킷 뒤 시간을 보고 [marksMs](2·5·10초)에서 한 번씩, 그 뒤로는 [repeatMs](30초)마다 한 번 알린다.
 * 새 패킷이 오면(마지막 패킷 시각이 바뀌면) 처음부터 센다. 감시 스레드 하나만 부른다. 안드로이드 없이 시험한다(StallWatchTest).
 */
class StallWatch(private val marksMs: LongArray = MARKS_MS, private val repeatMs: Long = REPEAT_MS) {
    private var base = Long.MIN_VALUE
    private var idx = 0

    /** 지금 빈틈에서 한 번이라도 알렸나. */
    var reported = false
        private set

    /** [idx] 번째 문턱(ms). 정한 문턱을 다 넘으면 마지막 문턱 뒤 [repeatMs] 마다. */
    private fun mark(i: Int): Long = if (i < marksMs.size) marksMs[i] else marksMs.last() + (i - marksMs.size + 1) * repeatMs

    /**
     * [lastPacketMs] 는 마지막 패킷 시각(아직 없으면 세션을 연 시각), [nowMs] 는 지금(같은 시계). 알릴 때면 빈틈 ms, 아니면 null.
     * 감시가 늦게 깨어 문턱 여럿을 한 번에 넘었으면 한 번만 알린다.
     */
    fun tick(lastPacketMs: Long, nowMs: Long): Long? {
        if (lastPacketMs != base) { base = lastPacketMs; idx = 0; reported = false }
        val gap = nowMs - base
        if (gap < mark(idx)) return null
        while (gap >= mark(idx)) idx++
        reported = true
        return gap
    }

    companion object {
        val MARKS_MS = longArrayOf(2_000, 5_000, 10_000)
        const val REPEAT_MS = 30_000L

        /**
         * 세션이 멈춘 채 끝났나(`Stall open_at_end`): 마지막 패킷 뒤 [minMs] 이상이면 그 빈틈 ms, 아니면 null.
         * 다음 패킷이 와서 닫힌 멈춤은 연결 고리가 이미 셌으니, 끝에 열려 있는 것만 여기서 센다(두 번 세지 않는다).
         */
        fun openAtEnd(lastPacketMs: Long, nowMs: Long, minMs: Long): Long? = (nowMs - lastPacketMs).takeIf { it >= minMs }
    }
}
