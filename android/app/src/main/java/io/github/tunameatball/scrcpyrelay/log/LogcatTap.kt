package io.github.tunameatball.scrcpyrelay.log

import android.os.Process
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * 우리 프로세스의 logcat(W 이상, 그리고 주 스레드가 늦어 프레임을 건너뛴 `Choreographer: Skipped N frames` 의 I)을 앱 로그에 `Logcat line=…` 로 옮긴다. MediaCodec/Codec2/SurfaceView/ConnectivityService 가
 * 문제를 우리 프로세스 logcat 에만 남기는 경우가 있어서. 자기 프로세스 로그는 권한 없이 읽힌다.
 * 앱 자신의 태그는 뺀다(겹치지 않게). 50줄/5초 제한, 넘친 수를 남긴다. logcat 이 죽으면 10초 뒤 다시 띄운다.
 * Logcat 줄 자체는 I 레벨로 logcat 에 비치므로(*:W 로 읽어) 되돌아 들어오지 않는다.
 */
object LogcatTap {
    @Volatile private var started = false
    private val limiter = io.github.tunameatball.scrcpyrelay.stats.StallLimiter(max = 50, windowMs = 5_000)
    private val dedupe = LogcatDedupe(5_000)

    fun start() {
        if (started) return
        started = true
        Thread({ loop() }, "logcat-tap").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        // 새 줄이 없어도 창이 끝난 되풀이 요약을 남기도록 1초마다 비운다.
        Thread({
            Bg.guard("logcat_repeat") {
                while (true) {
                    Thread.sleep(1_000)
                    flushRepeats()
                }
            }
        }, "logcat-repeat").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    private fun flushRepeats() {
        dedupe.flush(android.os.SystemClock.elapsedRealtime()).forEach { AppLog.i("Logcat", it) }
    }

    private fun loop() {
        val pid = Process.myPid()
        while (true) {
            val startedAt = System.currentTimeMillis()
            var exit: Int? = null
            try {
                // -T 1: 지난 버퍼를 다시 읽지 않고 지금부터(마지막 1줄은 앱 줄이 아니면 같이 남는다).
                val p = ProcessBuilder("logcat", "-v", "threadtime", "-T", "1", "--pid=$pid", "Choreographer:I", "*:W").redirectErrorStream(true).start()
                BufferedReader(InputStreamReader(p.inputStream)).use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.startsWith("---------") || LogcatParse.isOwn(line)) continue
                        val now = android.os.SystemClock.elapsedRealtime()
                        val e = LogcatParse.parse(line)
                        if (!dedupe.offer(e?.tag ?: "-", e?.message ?: line, now)) continue
                        val (ok, dropped) = limiter.allow(android.os.SystemClock.elapsedRealtime())
                        if (dropped > 0) AppLog.i("Logcat", "dropped_prev_window=$dropped")
                        if (ok) AppLog.i("Logcat", "line=${AppLog.q(line)}")
                    }
                }
                exit = runCatching { p.waitFor() }.getOrNull()
            } catch (t: Throwable) {
                AppLog.caught("logcat_tap", t)
            }
            AppLog.i("Logcat", "restart exit=${exit ?: "-"} ran_ms=${System.currentTimeMillis() - startedAt} after_ms=10000")
            Thread.sleep(10_000)
        }
    }
}
