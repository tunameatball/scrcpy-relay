package io.github.tunameatball.scrcpyrelay.log

import java.io.Closeable
import java.io.IOException

/**
 * 중계기 로그 연결 하나를 이어 쓴다(0.6.3). 시계 탐침·표시·올리기가 같은 연결을 쓴다. 안드로이드 API 없이 시험한다(ReusedConnTest).
 *
 * 중계기는 30초 쉰 로그 연결을 닫는다(relay logup `logIdle`). 앱은 시계를 60초마다, 연결 뒤 올리기를 30초 뒤에 해서 닫히는 순간과 겹쳐
 * EOF 를 받았다(실기기 0.6.2: `Upload fail … EOFException` 7번, 시계 탐침 30.05초 뒤 올리기). 그래서
 * - [get] 은 [maxIdleMs] 넘게 쉰 연결을 쓰지 않고 새로 연다(중계기가 닫기 전에).
 * - [use] 는 이어 쓴 연결에서 IOException 이 나면 새 연결로 한 번 더 한다([retryable] 이 아니면 말고: 중계기 ERR·취소).
 *
 * 한 스레드(log-sync)가 부른다. [abort] 만 다른 스레드에서 막힌 보내기를 깨우려고 부른다.
 */
class ReusedConn<C : Closeable>(
    private val open: () -> C,
    private val nowMs: () -> Long,
    private val maxIdleMs: Long = MAX_IDLE_MS,
) {
    @Volatile private var conn: C? = null
    private var lastUsedMs = 0L

    val isOpen: Boolean get() = conn != null

    /** 지금 연결. 없거나 [maxIdleMs] 넘게 쉬었으면 새로 연다. */
    fun get(): C {
        val c = conn
        if (c != null && nowMs() - lastUsedMs < maxIdleMs) return c
        close()
        return open().also { conn = it; lastUsedMs = nowMs() }
    }

    /**
     * [op] 를 한다. 이어 쓴(이번에 새로 열지 않은) 연결에서 [retryable] IOException 이 나면 닫고 새 연결로 한 번 더, 그 전에 [onRetry].
     * 실패하면 연결을 닫고 예외를 그대로 낸다.
     */
    fun <T> use(retryable: (IOException) -> Boolean = { true }, onRetry: (IOException) -> Unit = {}, op: (C) -> T): T {
        val reused = conn != null && nowMs() - lastUsedMs < maxIdleMs
        try {
            return op(get()).also { lastUsedMs = nowMs() }
        } catch (e: IOException) {
            close()
            if (!reused || !retryable(e)) throw e
            onRetry(e)
        } catch (e: Throwable) {
            close()
            throw e
        }
        try {
            return op(get()).also { lastUsedMs = nowMs() }
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    /** 쓴 것으로 친다(연결을 [get] 으로 꺼내 직접 쓴 뒤). */
    fun touch() { if (conn != null) lastUsedMs = nowMs() }

    fun close() {
        val c = conn
        conn = null
        if (c != null) runCatching { c.close() }
    }

    /** 다른 스레드에서: 막힌 보내기를 깨우려고 소켓만 닫는다(정리는 log-sync 스레드의 실패 처리가 한다). */
    fun abort() { conn?.let { runCatching { it.close() } } }

    companion object {
        /** 중계기 logIdle(30초)보다 넉넉히 짧게. */
        const val MAX_IDLE_MS = 20_000L
    }
}
