package io.github.tunameatball.scrcpyrelay.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 붙든 출력 버퍼의 수명: 번호마다 그리기·버리기 가운데 하나를 꼭 한 번. */
class CatchupOutputsTest {
    /** MediaCodec 의 출력 버퍼 흉내: 나가 있는 번호만 돌려받는다(두 번 돌려주거나 멈춘 뒤 돌려주면 실패). */
    private class Codec(val catchup: GopCatchup) {
        val out = mutableSetOf<Int>()
        val log = mutableListOf<String>()
        var stopped = false
        private var next = 0
        val outputs = CatchupOutputs(catchup, show = { i, p -> give(i); log += "show $p" }, discard = { i, p -> give(i); log += "drop $p" })

        private fun give(i: Int) { assertTrue("멈춘 뒤 돌려줌", !stopped); assertTrue("나가 있지 않은 번호 $i", out.remove(i)) }
        fun output(pts: Long, ms: Double) { val i = next++; out += i; outputs.onOutput(i, pts, ms) }
        /** MediaCodec.stop: 나가 있던 버퍼를 모두 거둔다. */
        fun stop() { stopped = true; out.clear() }
    }

    /** 멈춘 화면의 GOP: 입력 [n] 개가 한꺼번에 오고 3ms 마다 하나씩 나온다. */
    private fun burst(c: Codec, n: Int, base: Long = 0, at: Double = 0.0) {
        for (i in 0 until n) c.catchup.onInput(base + i * 16_667L, at)
        for (i in 0 until n) c.output(base + i * 16_667L, at + 3 * (i + 1))
    }

    @Test fun holdsOnlyTheLastAndShowsItOnceWhenIdle() {
        val c = Codec(GopCatchup())
        burst(c, 4)
        assertEquals(listOf("show 0", "drop 16667", "drop 33334"), c.log)
        assertEquals(1, c.out.size)
        c.outputs.onIdle(91.0)
        assertEquals(3, c.log.size)
        c.outputs.onIdle(92.0); c.outputs.onIdle(112.0); c.outputs.onIdle(5_000.0)
        assertEquals("show 50001", c.log.last())
        assertEquals(4, c.log.size)
        assertTrue(c.out.isEmpty())
    }

    @Test fun drawnOutputFreesTheHeldOneFirst() {
        val c = Codec(GopCatchup())
        burst(c, 3)
        c.catchup.onInput(100_000, 300.0)
        c.output(100_000, 303.0) // 받는 빠르기가 실시간이고 가장 새것: 따라잡음
        assertEquals(listOf("show 0", "drop 16667", "drop 33334", "show 100000"), c.log)
        assertTrue(c.out.isEmpty())
        c.outputs.onIdle(1_000.0)
        assertEquals(4, c.log.size)
    }

    /** 새 세션(같은 디코더): 앞 영상의 붙든 것은 그리지 않고 돌려준다. 새 영상은 처음부터. */
    @Test fun newSessionDropsTheHeldOutput() {
        val c = Codec(GopCatchup())
        burst(c, 3)
        c.catchup.reset()
        c.outputs.onIdle(1_000.0); c.outputs.onIdle(1_020.0)
        assertEquals(listOf("show 0", "drop 16667", "drop 33334"), c.log)
        assertTrue(c.out.isEmpty())
        burst(c, 2, base = 9_000_000, at = 2_000.0)
        c.outputs.onIdle(2_100.0)
        assertEquals(listOf("show 9000000", "show 9016667"), c.log.drop(3))
        assertTrue(c.out.isEmpty())
    }

    /** 새 세션 바로 뒤 쉼 없이 새 출력이 와도 앞의 것을 한 번만 돌려준다. */
    @Test fun newSessionWithoutAnIdleGap() {
        val c = Codec(GopCatchup())
        burst(c, 2)
        c.catchup.reset()
        burst(c, 2, base = 9_000_000, at = 10.0)
        assertEquals(listOf("show 0", "drop 16667", "show 9000000"), c.log)
        assertEquals(1, c.out.size)
    }

    /** 디코더를 닫거나 다시 만들기: 멈춘 디코더에 돌려주지 않고, 새 디코더는 앞의 번호를 모른다. */
    @Test fun closeAndRestartNeverTouchTheOldCodec() {
        val g = GopCatchup()
        val a = Codec(g)
        burst(a, 3)
        a.stop()
        val b = Codec(g) // 출력 고리마다 새로 만든다. 따라잡기 상태는 이어진다
        b.outputs.onIdle(1_000.0)
        assertTrue(b.log.isEmpty())
        g.reset()
        burst(b, 3, at = 2_000.0)
        b.outputs.onIdle(2_100.0)
        assertEquals(listOf("show 0", "drop 16667", "show 33334"), b.log)
        assertEquals(listOf("show 0", "drop 16667"), a.log)
        assertTrue(b.out.isEmpty())
    }
}
