package io.github.tunameatball.scrcpyrelay.session

import io.github.tunameatball.scrcpyrelay.session.ReconnectPolicy.Next
import io.github.tunameatball.scrcpyrelay.session.ReconnectPolicy.State
import org.junit.Assert.assertEquals
import org.junit.Test

class ReconnectPolicyTest {
    private fun d(prev: State, lengthMs: Long = 60_000, disc: Boolean = false, running: Boolean = true,
                  switched: Boolean = false, changed: Boolean = false, stuck: Boolean = false, relayDown: Boolean = false) =
        ReconnectPolicy.decide(prev, lengthMs, disc, running, switched, changed, stuck, relayDown)

    @Test fun backoff() {
        assertEquals(listOf(0L, 0L, 500L, 1_000L, 2_000L, 4_000L, 4_000L, 4_000L), (0..7).map { ReconnectPolicy.backoffMs(it) })
    }

    @Test fun orderUserThenStopThenSwitchThenSetting() {
        val p = State(2, 1)
        assertEquals(Next.UserDisconnect, d(p, disc = true, running = false, switched = true).first)
        assertEquals(Next.Stopped, d(p, running = false, switched = true, changed = true).first)
        assertEquals(Next.TransportSwitched to State(2, 0), d(p, lengthMs = 10, switched = true, changed = true))
        assertEquals(Next.SettingChanged to State(2, 0), d(p, lengthMs = 10, changed = true))
    }

    @Test fun longSessionResetsQuickFailsAndWaitsOneSecond() {
        assertEquals(Next.Retry(1_000L, 1) to State(0, 1), d(State(3, 0), lengthMs = 5_000))
    }

    @Test fun attemptsAfterThreeWaitThreeSeconds() {
        assertEquals(Next.Retry(1_000L, 2) to State(0, 2), d(State(0, 1)))
        assertEquals(Next.Retry(3_000L, 3) to State(0, 3), d(State(0, 2)))
    }

    @Test fun quickSessionsGrowBackoffThenGiveUpAtFive() {
        var s = State(0, 0)
        val sleeps = mutableListOf<Long>()
        repeat(4) {
            val (n, ns) = d(s, lengthMs = 100)
            sleeps += (n as Next.Retry).sleepMs
            s = ns
        }
        assertEquals(listOf(1_000L, 1_000L, 3_000L, 3_000L), sleeps)
        assertEquals(Next.GiveUp(5), d(s, lengthMs = 100).first)
    }

    @Test fun captureResetUsesBackoffOnlyAndResetsAttempt() {
        assertEquals(Next.CaptureReset(0L) to State(1, 0), d(State(0, 2), lengthMs = 100, stuck = true))
        assertEquals(Next.CaptureReset(1_000L) to State(3, 0), d(State(2, 0), lengthMs = 100, stuck = true))
    }

    /** 중계기 30초 멈춤에 짧은 세션 5번(29초)으로 그만두던 것. 중계기 거절은 2초마다 60번(약 2분)까지, 짧은 세션 셈은 그대로. */
    @Test fun relayDownRetriesEveryTwoSecondsForTwoMinutes() {
        var s = State(1, 2)
        repeat(60) { i ->
            val (n, ns) = d(s, lengthMs = 50, relayDown = true)
            assertEquals(Next.RelayDown(2_000L, i + 1), n)
            assertEquals(1, ns.quickFails); assertEquals(0, ns.attempt)
            s = ns
        }
        assertEquals(Next.GiveUp(1), d(s, lengthMs = 50, relayDown = true).first)
        // 다시 붙어 오래 버티면 셈이 처음부터다.
        assertEquals(State(0, 1, 0), d(State(0, 0, 30)).second)
    }

    /** 같은 까닭(예: 디코더 CodecException)으로 이어 실패하면 1·2·4·8초로 늘린다. 다른 까닭·오래 간 세션은 처음부터. */
    @Test fun sameCauseGrowsWait() {
        fun dc(prev: State, cause: String?, lengthMs: Long = 200) =
            ReconnectPolicy.decide(prev, lengthMs, false, true, false, false, false, false, cause)
        var s = State(0, 0)
        val sleeps = mutableListOf<Long>()
        repeat(4) {
            val (n, ns) = dc(s, "CodecException")
            sleeps += (n as Next.Retry).sleepMs
            s = ns
        }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L), sleeps)
        assertEquals(3, s.sameCause)
        // 다른 까닭이면 다시 처음(보통 기다림).
        val (other, os) = dc(State(1, 1, lastCause = "CodecException", sameCause = 2), "IOException")
        assertEquals(Next.Retry(1_000L, 2), other)
        assertEquals(0, os.sameCause)
        // 오래 간 세션 뒤 같은 까닭은 이어진 것으로 세지 않는다.
        assertEquals(0, dc(State(0, 0, lastCause = "CodecException", sameCause = 3), "CodecException", lengthMs = 60_000).second.sameCause)
        assertEquals(listOf(0L, 2_000L, 4_000L, 8_000L, 8_000L), (0..4).map { ReconnectPolicy.sameCauseMs(it) })
    }
}
