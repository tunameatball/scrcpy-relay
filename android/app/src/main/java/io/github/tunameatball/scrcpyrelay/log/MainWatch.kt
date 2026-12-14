package io.github.tunameatball.scrcpyrelay.log

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 주 스레드 막힘 감시. 터치는 주 스레드로 들어와 조작 줄로 가므로, 주 스레드가 막히면 원격 입력이 늦는다(ANR 에 가까운 것도).
 * 배경 스레드가 1초마다 주 Looper 에 빈 일을 하나 넣고, 그 일이 [BlockReport.THRESHOLD_MS] 넘게 늦게 돌면 `Main block ms=` 한 줄.
 * 앞 일이 아직 안 돌았으면 새로 넣지 않는다(한 번 막힘이 줄 여럿이 되지 않게). 줄은 1분에 5줄까지. 앱이 앞에 있을 때만 돈다(RedroidApp).
 */
object MainWatch {
    private const val PERIOD_MS = 1_000L
    @Volatile private var thread: Thread? = null
    private val report = BlockReport()

    fun start() {
        if (thread != null) return
        // 시작 전에 넣는다: 고리는 thread === 자기 일 때만 돈다.
        val t = Thread({ loop() }, "main-watch").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        thread = t
        t.start()
    }

    fun stop() {
        thread?.interrupt()
        thread = null
    }

    private fun loop() {
        val me = Thread.currentThread()
        val main = Handler(Looper.getMainLooper())
        val pending = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            while (thread === me) {
                if (pending.compareAndSet(false, true)) {
                    val posted = SystemClock.uptimeMillis()
                    main.post {
                        pending.set(false)
                        val now = SystemClock.uptimeMillis()
                        report.line(now - posted, now)?.let { AppLog.w("Main", it) }
                    }
                }
                Thread.sleep(PERIOD_MS)
            }
        } catch (_: InterruptedException) {
        }
    }
}

/** 막힘 한 번을 남길지와 그 줄(안드로이드 없이 시험, BlockReportTest). [THRESHOLD_MS] 넘을 때만, 1분 5줄. 버린 수는 다음 줄에. */
class BlockReport(private val thresholdMs: Long = THRESHOLD_MS, max: Int = 5, windowMs: Long = 60_000) {
    private val limiter = io.github.tunameatball.scrcpyrelay.stats.StallLimiter(max, windowMs)

    fun line(lagMs: Long, nowMs: Long): String? {
        if (lagMs <= thresholdMs) return null
        val (ok, dropped) = limiter.allow(nowMs)
        if (!ok) return null
        return "block ms=$lagMs" + if (dropped > 0) " dropped_prev_window=$dropped" else ""
    }

    companion object {
        const val THRESHOLD_MS = 250L
    }
}
