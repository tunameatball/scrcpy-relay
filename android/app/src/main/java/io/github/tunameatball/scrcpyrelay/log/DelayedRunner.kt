package io.github.tunameatball.scrcpyrelay.log

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * `Handler.postDelayed`·`removeCallbacks` 꼴을 코루틴으로(0.6.5). 같은 Runnable 을 다시 걸면 앞의 것은 거둔다.
 * 디바운서·스케줄러(NetChangeDebouncer·RelayCheckScheduler)는 post/cancel 을 받아 시험하므로 그 자리에 넘긴다.
 * [scope] 는 화면의 lifecycleScope(화면이 없어지면 함께 멈춘다). UI 스레드에서만 부른다.
 */
class DelayedRunner(private val scope: CoroutineScope) {
    private val jobs = HashMap<Runnable, Job>()

    fun post(ms: Long, r: Runnable) {
        jobs.remove(r)?.cancel()
        jobs[r] = scope.launch { delay(ms); jobs.remove(r); r.run() }
    }

    fun cancel(r: Runnable) { jobs.remove(r)?.cancel() }

    fun pending(r: Runnable): Boolean = jobs[r]?.isActive == true
}
