package io.github.tunameatball.scrcpyrelay.session

/**
 * 세션이 끝난 뒤 다음에 무엇을 할지.
 * 순서: 사용자가 끊음 → 화면을 벗어남 → 전송 길 바꿈 → 설정 바꿈(fps·소리·방식) → 짧은 세션 연속 상한 → 캡처 다시 시작 → 기다렸다 다시.
 */
object ReconnectPolicy {
    /** 이보다 짧게 끝난 세션이 [MAX_QUICK_FAILS] 번 이어지면 다시 연결을 멈춘다. */
    const val QUICK_SESSION_MS = 5_000L
    const val MAX_QUICK_FAILS = 5
    /**
     * 중계기 자체가 안 받을 때(연결 거절, 0.6.0): 중계기가 짧게 다시 뜨는 일(배포·재시작 30초쯤)을 넘기려고 짧은 세션으로 세지 않고
     * [RELAY_DOWN_RETRY_MS] 마다 [RELAY_DOWN_MAX_TRIES] 번(약 2분)까지 다시 붙는다. 30초 멈춤에 짧은 세션 5번으로
     * 29초에 그만둬, 2초 뒤 다시 뜬 중계기에 붙지 못했다.
     */
    const val RELAY_DOWN_RETRY_MS = 2_000L
    const val RELAY_DOWN_MAX_TRIES = 60

    sealed interface Next {
        /** 사용자가 끊었다. 끝 줄까지 올리고 고리를 끝낸다. */
        data object UserDisconnect : Next
        /** 화면을 벗어났다(onStop). */
        data object Stopped : Next
        /** 중계기에 못 붙어 다음 길로 내려갔다: 기다리지 않고 바로 다시. */
        data object TransportSwitched : Next
        /** 사용자가 fps·소리·연결 방식을 바꿨다: 기다리지 않고, 짧은 세션으로 세지 않고 바로 다시. */
        data object SettingChanged : Next
        /** 짧은 세션이 상한만큼 이어졌다: 멈추고 연결 화면으로. */
        data class GiveUp(val quickFails: Int) : Next
        /** 끊김이 아니라 화면 변화(캡처 멈춤): [backoffMs] 만큼만 기다리고 바로 다시. */
        data class CaptureReset(val backoffMs: Long) : Next
        /** 끊겼다: [sleepMs] 기다렸다가 다시([attempt] 번째). */
        data class Retry(val sleepMs: Long, val attempt: Int) : Next
        /** 중계기가 안 받는다: [sleepMs] 뒤 다시([tries] 번째). 짧은 세션 셈은 그대로 둔다. */
        data class RelayDown(val sleepMs: Long, val tries: Int) : Next
    }

    /** [lastCause]·[sameCause]: 바로 앞 오류 세션의 까닭(예외 이름)과 같은 까닭이 이어진 수. */
    data class State(val quickFails: Int, val attempt: Int, val relayDownTries: Int = 0, val lastCause: String? = null, val sameCause: Int = 0)

    /**
     * 같은 까닭으로 이어 실패할 때의 기다림: 1번째 0(보통 기다림), 2번째 2초, 3번째 4초, 그 뒤 8초.
     * 예: 디코더 NO_MEMORY 처럼 곧바로 다시 붙으면 같은 실패가 되풀이되므로 기다림을 늘린다.
     */
    fun sameCauseMs(sameCause: Int): Long = if (sameCause <= 0) 0L else minOf(1_000L shl sameCause, SAME_CAUSE_MAX_MS)
    const val SAME_CAUSE_MAX_MS = 8_000L

    /** 짧은 세션이 이어진 수에 따른 기다림: 0, 0, 0.5, 1, 2, 4초(상한). */
    fun backoffMs(quickFails: Int): Long = if (quickFails <= 1) 0L else 500L shl (quickFails - 2).coerceAtMost(3)

    /**
     * [prev] 는 이 세션 전의 셈. 돌려주는 State 는 다음 세션에 쓸 셈이다(바로 다시 붙는 경우 attempt 를 0 으로).
     * 전송 길·설정 바꿈은 짧은 세션 셈을 건드리지 않는다.
     */
    fun decide(
        prev: State,
        lengthMs: Long,
        disconnectRequested: Boolean,
        running: Boolean,
        transportSwitched: Boolean,
        settingChanged: Boolean,
        stuck: Boolean,
        relayDown: Boolean = false,
        /** 오류로 끝났으면 그 까닭(예외 이름), 아니면 null. */
        cause: String? = null,
    ): Pair<Next, State> {
        if (disconnectRequested) return Next.UserDisconnect to prev
        if (!running) return Next.Stopped to prev
        if (transportSwitched) return Next.TransportSwitched to prev.copy(attempt = 0)
        if (settingChanged) return Next.SettingChanged to prev.copy(attempt = 0)
        if (relayDown) {
            val n = prev.relayDownTries + 1
            if (n > RELAY_DOWN_MAX_TRIES) return Next.GiveUp(prev.quickFails) to prev.copy(relayDownTries = n)
            return Next.RelayDown(RELAY_DOWN_RETRY_MS, n) to prev.copy(attempt = 0, relayDownTries = n)
        }
        val quick = if (lengthMs < QUICK_SESSION_MS) prev.quickFails + 1 else 0
        if (quick >= MAX_QUICK_FAILS) return Next.GiveUp(quick) to prev.copy(quickFails = quick)
        val backoff = backoffMs(quick)
        if (stuck) return Next.CaptureReset(backoff) to State(quick, 0)
        val attempt = prev.attempt + 1
        // 같은 까닭이 이어지면 기다림을 늘린다. 오래 간 세션이 끼면 처음부터.
        val same = if (cause != null && quick > 0 && cause == prev.lastCause) prev.sameCause + 1 else 0
        val sleep = maxOf(backoff, if (attempt < 3) 1_000L else 3_000L, sameCauseMs(same))
        return Next.Retry(sleep, attempt) to State(quick, attempt, lastCause = cause, sameCause = same)
    }
}
