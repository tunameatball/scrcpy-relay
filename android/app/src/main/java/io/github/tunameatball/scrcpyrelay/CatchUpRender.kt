package io.github.tunameatball.scrcpyrelay

/**
 * 따라잡기 그리기 규칙(다시 맞추기, protocol/PROTOCOL.md "다시 맞추기"). 디코더 출력마다 그릴지 정한다. 안드로이드 없이 시험한다
 * (CatchUpRenderTest 가 protocol/resync_vectors.json "render" 를 돌린다 — 웹과 같은 표).
 *
 * 1. 따라잡기 목표가 있고 pts < 목표 → 그리지 않는다(CATCHUP).
 * 2. 아니고 pts ≤ 마지막으로 그린 pts → 그리지 않는다(OLD: 다시 맞춘 GOP 의 앞부분이 이미 그린 화면보다 이르다).
 * 3. 그 밖 그린다. 목표가 있었으면 따라잡기 끝(RENDER_DONE).
 * 목표에 [timeoutMs] 안에 닿지 못하면 버린다. 세션 메타(새 영상)면 둘 다 비운다. scrcpy 영상에는 B 프레임이 없어 pts 는 디코드 차례대로 는다.
 * 디코더 출력 스레드와 받기 스레드가 함께 부르므로 동기화한다.
 */
class CatchUpRender(private val timeoutMs: Long = 5_000) {
    enum class Out { CATCHUP, OLD, RENDER, RENDER_DONE }

    /** 끝난 따라잡기 하나(로그용). */
    data class Done(val why: String, val ms: Long, val catchupN: Int, val oldN: Int, val timedOut: Boolean)

    private var lastPts = -1L
    private var target = -1L
    private var startedMs = 0L
    private var why = "-"
    private var catchupN = 0
    private var oldN = 0
    /** 따라잡기가 끝나면(그렸거나 시간이 다 됐다) 채운다. [takeDone] 이 한 번 꺼낸다. */
    private var done: Done? = null

    @Synchronized fun session() { lastPts = -1; target = -1 }

    /** 다시 맞추기를 보냈다: [targetPts] 전은 그리지 않는다. 목표를 모르면(-1) 2번 규칙만. */
    @Synchronized fun catchUp(targetPts: Long, nowMs: Long, why: String) {
        target = targetPts; startedMs = nowMs; this.why = why; catchupN = 0; oldN = 0
        if (targetPts < 0) target = Long.MIN_VALUE + 1 // 목표 없음: 시간 재기만(첫 그림에서 끝)
    }

    val active: Boolean @Synchronized get() = target != -1L

    @Synchronized fun decide(pts: Long, nowMs: Long): Out {
        if (target != -1L && nowMs - startedMs > timeoutMs) {
            done = Done(why, nowMs - startedMs, catchupN, oldN, timedOut = true); target = -1
        }
        if (target != -1L && pts < target) { catchupN++; return Out.CATCHUP }
        if (lastPts >= 0 && pts <= lastPts) { if (target != -1L) oldN++; return Out.OLD }
        lastPts = pts
        if (target != -1L) {
            done = Done(why, nowMs - startedMs, catchupN, oldN, timedOut = false); target = -1
            return Out.RENDER_DONE
        }
        return Out.RENDER
    }

    @Synchronized fun takeDone(): Done? = done.also { done = null }
}
