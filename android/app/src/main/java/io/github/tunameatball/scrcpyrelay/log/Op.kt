package io.github.tunameatball.scrcpyrelay.log

/**
 * 동작 하나의 소요 시간과 결과를 한 줄로(0.2.2): `<tag> <name> ms= result=ok|fail|timeout|cancelled [칸들]`.
 * 새 동작은 이것으로 감싸면 ms·result 가 빠지지 않는다. 기존 줄의 이름·칸은 바꾸지 않고 칸만 더한다(로그를 읽는 도구가 쓴다).
 */
object Op {
    /** 예외를 결과로 가른다. */
    fun resultOf(t: Throwable?): String = when (t) {
        null -> "ok"
        is java.net.SocketTimeoutException, is java.util.concurrent.TimeoutException -> "timeout"
        is InterruptedException, is java.util.concurrent.CancellationException -> "cancelled"
        else -> if (t.javaClass.simpleName.contains("Timeout")) "timeout" else "fail"
    }

    /**
     * [block] 을 돌리고 끝에 한 줄. 예외는 결과를 적은 뒤 그대로 던진다. [fields] 는 끝난 뒤 읽는다(결과에 따라 칸을 더하려고).
     */
    fun <T> run(tag: String, name: String, fields: (T?) -> String = { "" }, now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
                log: (String, String) -> Unit = { t, m -> AppLog.i(t, m) }, block: () -> T): T {
        val t0 = now()
        try {
            val r = block()
            log(tag, line(name, now() - t0, "ok", fields(r)))
            return r
        } catch (e: Throwable) {
            log(tag, line(name, now() - t0, resultOf(e), "err=${e.javaClass.simpleName}" + fields(null).let { if (it.isEmpty()) "" else " $it" }))
            throw e
        }
    }

    fun line(name: String, ms: Long, result: String, fields: String = ""): String =
        "$name ms=$ms result=$result" + if (fields.isEmpty()) "" else " $fields"
}
