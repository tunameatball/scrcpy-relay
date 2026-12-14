package io.github.tunameatball.scrcpyrelay.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImeCountersTest {
    @Test fun stateFieldsOrderAndConnect() {
        val c = ImeCounters(versionCode = 3, createdAtMs = 1_765_512_345_678)
        c.edit(); c.edit(); c.edit(); c.dropNoIc(); c.commitFail(); c.stale(); c.stale(); c.bad()
        assertEquals(" edits_n=3 drop_no_ic_n=1 commit_fail_n=1 stale_n=2 bad_n=1 ver=3", c.stateFields("show"))
        assertEquals(" edits_n=3 drop_no_ic_n=1 commit_fail_n=1 stale_n=2 bad_n=1 ver=3 create_at=1765512345678", c.stateFields("connect"))
    }

    /** 중계기 sanitizeState(relay imelink.go)가 남기는 글자만: 소문자·숫자·_·=·x, 낱말 40자 이하. */
    @Test fun survivesRelaySanitize() {
        val c = ImeCounters(versionCode = 12, createdAtMs = Long.MAX_VALUE)
        repeat(1000) { c.edit() }
        for (w in c.stateFields("connect").trim().split(' ')) {
            assertTrue(w, w.length <= 40 && w.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '=' })
        }
    }

    /** edit_drop STATE 는 5초에 한 번: 처음은 바로, 그 뒤는 남은 시간만큼 미룬다. */
    @Test fun dropStateEveryFiveSeconds() {
        val c = ImeCounters(1, 0)
        assertEquals(0L, c.dropStateDelayMs(10_000))
        c.dropStateSent(10_000)
        assertEquals(4_000L, c.dropStateDelayMs(11_000))
        assertEquals(0L, c.dropStateDelayMs(15_000))
        assertEquals(0L, c.dropStateDelayMs(20_000))
    }
}
