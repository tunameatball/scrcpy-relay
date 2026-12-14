package io.github.tunameatball.scrcpyrelay.log

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import io.github.tunameatball.scrcpyrelay.quietly

/**
 * 뒷일. 본문에서 무엇이 새어 나와도 앱이 죽지 않게 받는다(0.1.20 실기기: 닫을 때 Path 핑 스레드의
 * InterruptedIOException 이 받히지 않아 매번 충돌했다). interrupt·취소는 조용히 끝내고, 그 밖은 `Caught where=<name>` 한 줄.
 * [onError] 는 화면을 바쁨 상태에서 풀어야 하는 곳에서 쓴다.
 *
 * 단발성 뒷일(확인·받기·가져오기 등)은 [launch](코루틴, 0.6.5). 막혀 도는 루프(미디어 받기·디코더·logcat·핑 프로세스)는 [thread] 그대로다.
 */
object Bg {
    /**
     * 앱 수명 범위: 화면이 닫혀도 이어 가야 하는 일(터널 끄기, VPN 놓기). 0.6.4 까지의 Thread 와 같다
     * (화면이 없어져도 끝까지 돈다). 화면에 묶인 일은 그 화면의 lifecycleScope 를 넘긴다.
     */
    val app: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun thread(name: String, daemon: Boolean = true, onError: ((Throwable) -> Unit)? = null, body: () -> Unit): Thread =
        Thread({ guard(name, onError, body) }, name).apply { isDaemon = daemon; start() }

    /** [scope] 에서 IO 디스패처로 [body] 를 돈다. 받기 규칙은 [thread] 와 같다(취소는 조용히). */
    fun launch(name: String, scope: CoroutineScope = app, onError: ((Throwable) -> Unit)? = null, body: suspend CoroutineScope.() -> Unit): Job =
        scope.launch(Dispatchers.IO + CoroutineName(name)) {
            try {
                body()
            } catch (e: CancellationException) {
                throw e
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                quietly { AppLog.caught(name, t) }
                quietly { onError?.invoke(t) }
            }
        }

    /** [thread] 의 받기만(시작은 부르는 쪽이 할 때). */
    fun guard(name: String, onError: ((Throwable) -> Unit)? = null, body: () -> Unit) {
        try {
            body()
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            quietly { AppLog.caught(name, t) }
            quietly { onError?.invoke(t) }
        }
    }
}
