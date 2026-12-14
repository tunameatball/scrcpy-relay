package io.github.tunameatball.scrcpyrelay.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayCheckSchedulerTest {
    /** 가짜 시계·핸들러. 확인은 [checkMs] 걸린다고 친다. */
    private class Rig(val checkMs: Long = 200) {
        var t = 0L
        val tasks = mutableListOf<Pair<Long, Runnable>>()
        val runs = mutableListOf<Pair<Long, Boolean>>()
        val s: RelayCheckScheduler
        init {
            s = RelayCheckScheduler(now = { t }, post = { d, r -> tasks += (t + d) to r }, cancel = { r -> tasks.removeAll { it.second === r } },
                run = { m -> runs += t to m; tasks += (t + checkMs) to Runnable { s.finished() } })
        }
        fun advance(to: Long) {
            while (true) {
                val next = tasks.filter { it.first <= to }.minByOrNull { it.first } ?: break
                tasks.remove(next); t = next.first; next.second.run()
            }
            t = to
        }
    }

    @Test fun fiveFastInputsCheckOnce() {
        val r = Rig()
        repeat(5) { r.s.input(); r.advance(r.t + 100) } // 0.1초마다 다섯 번
        r.advance(r.t + 2_000)
        assertEquals(1, r.runs.size)
        assertEquals(1_000L, r.runs[0].first) // 마지막 입력(400ms) + 0.6초
    }

    @Test fun tenTapsOnRefreshCheckOnceOrTwice() {
        val r = Rig()
        repeat(10) { r.s.manual(); r.advance(r.t + 50) }
        r.advance(r.t + 3_000)
        assertTrue("${r.runs}", r.runs.size in 1..2)
        r.runs.zipWithNext().forEach { (a, b) -> assertTrue(b.first - a.first >= 1_000) } // 시작 사이 1초 이상
    }

    @Test fun editDuringCheckRechecksOnceAfterward() {
        val r = Rig(checkMs = 1_500)
        r.s.periodic() // t=0 시작
        r.advance(300); r.s.inputDone() // 확인 중 값 바꿈 → 대기
        r.advance(400); r.s.inputDone() // 대기는 하나로 합친다
        r.advance(5_000)
        assertEquals(listOf(0L, 1_500L), r.runs.map { it.first }) // 끝나자마자(1초 간격은 이미 지남) 한 번 더
    }

    @Test fun refreshDuringCheckDoesNotSendButFlags() {
        val r = Rig(checkMs = 800)
        r.s.periodic()
        r.advance(100); r.s.manual(); r.s.manual()
        assertTrue(r.s.takeManualDuringRun())
        r.advance(5_000)
        assertEquals(1, r.runs.size) // 확인 중의 ↻ 는 새로 보내지 않는다
    }

    @Test fun minimumGapAcrossSources() {
        val r = Rig(checkMs = 100)
        r.s.periodic() // 0
        r.advance(300); r.s.manual() // 0.3초: 1초 간격 → 1.0초로 미룬다
        r.advance(500); r.s.inputDone() // 대기에 합친다
        r.advance(3_000)
        assertEquals(listOf(0L, 1_000L), r.runs.map { it.first })
        assertTrue(r.runs[1].second) // 합친 대기는 ↻ 표시를 지닌다
    }

    @Test fun stopClearsPending() {
        val r = Rig()
        r.s.input(); r.s.stop()
        r.advance(5_000)
        assertEquals(0, r.runs.size)
    }
}
