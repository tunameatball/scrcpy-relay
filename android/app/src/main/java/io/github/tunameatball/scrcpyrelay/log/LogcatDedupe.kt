package io.github.tunameatball.scrcpyrelay.log

/**
 * 같은 태그·메시지가 [windowMs] 안에 되풀이되면 첫 줄만 쓰고, 창이 끝날 때 `repeat n=…` 한 줄로 몇 번 더 왔는지 남긴다(정보는 버리지 않는다).
 * 예: 실기기의 `W libc: Access denied finding property …` 5초 8번, 디코더 만들 때 Capabilities `Unsupported …` 줄들.
 */
class LogcatDedupe(private val windowMs: Long = 5_000) {
    private class Slot(val startMs: Long, val tag: String, val message: String, var extra: Int = 0)
    private val slots = LinkedHashMap<String, Slot>()
    private val DIGITS = Regex("""\d+""")

    /** 이 줄을 써야 하면 true(창의 첫 줄). 되풀이면 false 이고 수만 센다. */
    @Synchronized
    fun offer(tag: String, message: String, nowMs: Long): Boolean {
        // 숫자만 다른 줄도 같은 줄로 센다(0.1.21: 닫을 때마다 `detachBuffer: slot N is not owned` 가 slot 번호만 바뀌어 60줄씩 남았다).
        // 요약에는 창의 첫 줄을 그대로 쓴다.
        val key = "$tag\u0000${message.replace(DIGITS, "#")}"
        val slot = slots[key]
        if (slot != null && nowMs - slot.startMs < windowMs) {
            slot.extra++
            return false
        }
        slots[key] = Slot(nowMs, tag, message)
        return true
    }

    /** 창이 끝난 것들의 `repeat` 요약(되풀이가 있었던 것만). 부르면 지운다. */
    @Synchronized
    fun flush(nowMs: Long): List<String> {
        val out = ArrayList<String>()
        val it = slots.entries.iterator()
        while (it.hasNext()) {
            val s = it.next().value
            if (nowMs - s.startMs >= windowMs) {
                if (s.extra > 0) out += "repeat n=${s.extra} window_ms=$windowMs tag=${AppLog.q(s.tag)} msg=${AppLog.q(s.message)}"
                it.remove()
            }
        }
        return out
    }
}
