package io.github.tunameatball.scrcpyrelay.vpn

/**
 * 터널을 막 켠 뒤 서버에 닿는지 빠르게 보기(0.3.2). 실기기 0.3.1: 핸드셰이크는 0.1초인데 `reach after_up` 이 매번 3.1초였다 —
 * 1초 시간 초과로 한 번씩 보면, 첫 SYN 이 버려졌을 때 1초 뒤 다시 보내기 직전에 끊겨 세 번을 헛돈다.
 * 그래서 짧게(300ms) 자주(150ms 간격) 본다. 시도마다 [onTry] 로 한 줄(n, ms, 결과, 길)을 남긴다. 안드로이드 없이 시험한다.
 */
class ReachProbe(
    private val now: () -> Long,
    private val sleep: (Long) -> Unit,
    private val tryTimeoutMs: Int = TRY_TIMEOUT_MS,
    private val intervalMs: Long = INTERVAL_MS,
) {
    data class Result(val ok: Boolean, val tries: Int, val ms: Long)

    /** [connect] 는 (시간 초과 ms) → 실패면 예외 이름, 성공이면 null. */
    fun run(totalMs: Long, cancelled: () -> Boolean, connect: (Int) -> String?, onTry: (n: Int, ms: Long, result: String) -> Unit): Result {
        val t0 = now()
        var n = 0
        while (!cancelled()) {
            // 이번 시도가 전체 상한을 넘기면 하지 않는다(첫 시도는 늘 한다).
            if (n > 0 && now() - t0 + tryTimeoutMs > totalMs) break
            n++
            val a = now()
            val err = connect(tryTimeoutMs)
            onTry(n, now() - a, err ?: "ok")
            if (err == null) return Result(true, n, now() - t0)
            if (now() - t0 + intervalMs >= totalMs) break
            sleep(intervalMs)
        }
        return Result(false, n, now() - t0)
    }

    companion object {
        const val TRY_TIMEOUT_MS = 300
        const val INTERVAL_MS = 150L
    }
}

/**
 * 네트워크 바뀜 모으기(0.3.2): 이어서 오는 바뀜(VPN 올라옴 → 기본 망 바뀜 → VALIDATED)을 [debounceMs] 동안 모아 한 번만 알린다.
 * 중계기 상태 확인의 1초 간격·한 번에 하나 규칙은 RelayCheckScheduler 가 그대로 맡는다. 안드로이드 없이 시험한다.
 */
class NetChangeDebouncer(
    private val post: (Long, Runnable) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val debounceMs: Long = 500,
    private val onSettled: (reasons: String) -> Unit,
) {
    private val reasons = LinkedHashSet<String>()
    private val fire = Runnable {
        val r = synchronized(reasons) { reasons.joinToString(",").also { reasons.clear() } }
        if (r.isNotEmpty()) onSettled(r)
    }

    fun changed(reason: String) {
        synchronized(reasons) { reasons += reason }
        cancel(fire); post(debounceMs, fire)
    }

    fun stop() { cancel(fire); synchronized(reasons) { reasons.clear() } }
}
