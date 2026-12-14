package io.github.tunameatball.scrcpyrelay.stats

/**
 * 멈춤(Stall) 줄을 [max] 줄 / [windowMs] 로 제한한다. 긴 끊김에 로그가 넘치지 않게. 넘쳐서 버린 수는 다음 창 첫 줄에 붙여 알린다.
 */
class StallLimiter(private val max: Int = 20, private val windowMs: Long = 5_000) {
    private var windowStart = Long.MIN_VALUE
    private var count = 0
    private var dropped = 0

    /** 남겨도 되면 (true, 지난 창에서 버린 수). */
    @Synchronized
    fun allow(nowMs: Long): Pair<Boolean, Int> {
        if (windowStart == Long.MIN_VALUE || nowMs - windowStart >= windowMs) {
            val prevDropped = dropped
            windowStart = nowMs
            count = 0
            dropped = 0
            count++
            return true to prevDropped
        }
        if (count < max) {
            count++
            return true to 0
        }
        dropped++
        return false to 0
    }
}
