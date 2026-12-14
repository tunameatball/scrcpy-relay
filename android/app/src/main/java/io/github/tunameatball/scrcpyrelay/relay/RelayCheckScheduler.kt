package io.github.tunameatball.scrcpyrelay.relay

/**
 * 중계기 상태 확인 횟수 규칙 하나(0.2.1). 안드로이드 없이 시험한다(RelayCheckSchedulerTest).
 *
 * - 입력: [input] 은 0.6초 디바운스. [inputDone](포커스가 빠짐·다음·완료)은 기다리지 않는다.
 * - 경로와 상관없이 확인 시작 사이는 [minGapMs](1초) 이상.
 * - 한 번에 하나. 확인 중에 온 요청은 "대기 1개" 로 합친다(값은 확인을 시작할 때 칸에서 읽으므로 늘 최신이다).
 *   끝나면 1초 간격을 지켜 대기분을 한 번 돌린다.
 * - 확인 중에 ↻([manual])는 새로 보내지 않는다. 다만 결과가 나오면 눌린 것으로 보이게 [run] 의 manual 을 켠다(아이콘은 계속 돈다).
 *
 * [post] 는 지연 뒤 실행(UI 핸들러), [cancel] 은 걸어 둔 것을 지운다. 모든 메서드는 같은 스레드(UI)에서 부른다.
 */
class RelayCheckScheduler(
    private val now: () -> Long,
    private val post: (delayMs: Long, task: Runnable) -> Unit,
    private val cancel: (task: Runnable) -> Unit,
    /** 확인 하나를 시작한다. 끝나면 [finished] 를 불러야 한다. */
    private val run: (manual: Boolean) -> Unit,
    private val debounceMs: Long = 600,
    private val minGapMs: Long = 1_000,
) {
    var running = false; private set
    var starts = 0; private set
    private var lastStart = Long.MIN_VALUE / 2
    /** 대기 1개: null = 없음, 값 = 그 대기가 ↻ 에서 왔는지. */
    private var pending: Boolean? = null
    private var manualDuringRun = false
    private var gapArmed = false

    private val debounced = Runnable { request(manual = false) }
    private val gapTask = Runnable { gapArmed = false; drain() }

    /** 칸을 고쳤다(0.6초 디바운스). */
    fun input() { cancel(debounced); post(debounceMs, debounced) }

    /** 포커스가 빠졌거나 다음·완료: 디바운스를 건너뛴다. */
    fun inputDone() { cancel(debounced); request(manual = false) }

    /** ↻. */
    fun manual() = request(manual = true)

    /** onResume·15초 주기. */
    fun periodic() = request(manual = false)

    fun request(manual: Boolean) {
        if (running) {
            if (manual) manualDuringRun = true else pending = (pending ?: false)
            return
        }
        pending = (pending ?: false) || manual
        drain()
    }

    /** 확인 하나가 끝났다(결과를 그렸다). */
    fun finished() {
        running = false
        drain()
    }

    /** 멈춤(화면이 안 보임): 걸어 둔 것과 대기를 지운다. 돌던 확인은 끝나면 finished 로 정리된다. */
    fun stop() {
        cancel(debounced); cancel(gapTask); gapArmed = false
        pending = null; manualDuringRun = false
    }

    /** 결과를 그릴 때: ↻ 가 확인 중에 눌렸는지(한 번 읽으면 지운다). */
    fun takeManualDuringRun(): Boolean = manualDuringRun.also { manualDuringRun = false }

    private fun drain() {
        val m = pending ?: return
        if (running) return
        val wait = lastStart + minGapMs - now()
        if (wait > 0) {
            if (!gapArmed) { gapArmed = true; post(wait, gapTask) }
            return
        }
        pending = null
        running = true
        lastStart = now()
        starts++
        run(m)
    }
}
