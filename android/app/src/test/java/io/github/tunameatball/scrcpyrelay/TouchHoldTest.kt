package io.github.tunameatball.scrcpyrelay

import io.github.tunameatball.scrcpyrelay.TouchHold.Companion.DOWN
import io.github.tunameatball.scrcpyrelay.TouchHold.Companion.MOVE
import io.github.tunameatball.scrcpyrelay.TouchHold.Companion.UP
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 세 손가락 메뉴가 Redroid 에 터치를 남기지 않게, 터치 시작을 60ms 붙잡기. 보낸 것과 보낸 시각을 본다. */
class TouchHoldTest {
    /** 손으로 돌리는 시계와 타이머. */
    private class Clock {
        var now = 0L
        private val tasks = ArrayList<Pair<Long, () -> Unit>>()
        fun later(d: Long, r: () -> Unit) { tasks += (now + d) to r }
        fun advance(to: Long) {
            while (true) {
                val next = tasks.filter { it.first <= to }.minByOrNull { it.first } ?: break
                tasks.remove(next); now = next.first; next.second()
            }
            now = to
        }
    }

    private val clock = Clock()
    private val sent = ArrayList<Pair<Long, TouchEv>>() // (보낸 시각, 이벤트)
    private fun hold(ms: Long = 60) = TouchHold(ms, { sent += clock.now to it }, clock::later)
    private fun ev(a: Int, id: Long, t: Long) = TouchEv(a, id, 10, 20, if (a == UP) 0f else 1f, t)
    private fun actions() = sent.map { it.second.action to it.second.id }

    @Test fun tripleWithinHoldSendsNothing() {
        val h = hold()
        h.down(ev(DOWN, 0, 0))
        clock.advance(10); h.event(ev(DOWN, 1, 10))
        clock.advance(15); h.event(ev(MOVE, 0, 15))
        clock.advance(25)
        // 셋째 손가락: TouchRouter 가 버린다.
        assertTrue(h.isHolding)
        assertEquals(2, h.discard())
        clock.advance(500)
        assertEquals(emptyList<Any>(), sent)
    }

    @Test fun longPressSendsHeldAtTimeoutThenLive() {
        val h = hold()
        h.down(ev(DOWN, 0, 0))
        clock.advance(30); h.event(ev(MOVE, 0, 30))
        clock.advance(59); assertTrue(sent.isEmpty())
        clock.advance(60)
        assertEquals(listOf(DOWN to 0L, MOVE to 0L), actions())
        assertEquals(listOf(60L, 60L), sent.map { it.first })
        assertFalse(h.isHolding)
        clock.advance(80); h.event(ev(MOVE, 0, 80))
        clock.advance(300); h.event(ev(UP, 0, 300), last = true)
        assertEquals(listOf(80L, 300L), sent.drop(2).map { it.first }) // 붙잡기 뒤는 바로
        assertEquals(UP, sent.last().second.action)
    }

    @Test fun quickTapKeepsPressDuration() {
        val h = hold()
        clock.advance(1_000)
        h.down(ev(DOWN, 0, 1_000))
        clock.advance(1_040); h.event(ev(UP, 0, 1_040), last = true)
        // DOWN 은 뗀 때 바로, UP 은 누른 시간(40ms) 뒤.
        assertEquals(listOf(1_040L to DOWN), sent.map { it.first to it.second.action })
        clock.advance(1_079); assertEquals(1, sent.size)
        clock.advance(1_080)
        assertEquals(listOf(1_040L to DOWN, 1_080L to UP), sent.map { it.first to it.second.action })
    }

    @Test fun nextTouchFlushesPendingUpFirst() {
        val h = hold()
        h.down(ev(DOWN, 0, 0))
        clock.advance(50); h.event(ev(UP, 0, 50), last = true)
        clock.advance(70) // UP 은 100 에 갈 참
        h.down(ev(DOWN, 0, 70)) // 다음 터치가 먼저 왔다: 앞 UP 을 먼저
        assertEquals(listOf(DOWN, UP), sent.map { it.second.action })
        assertEquals(70L, sent[1].first)
        clock.advance(200)
        assertEquals(listOf(DOWN, UP, DOWN), sent.map { it.second.action }) // 새 DOWN 은 붙잡기 뒤(130)
        assertEquals(130L, sent[2].first)
    }

    @Test fun twoFingerTapWithinHold() {
        val h = hold()
        h.down(ev(DOWN, 0, 0))
        clock.advance(10); h.event(ev(DOWN, 1, 10))
        clock.advance(30); h.event(ev(UP, 1, 30))
        clock.advance(45); h.event(ev(UP, 0, 45), last = true)
        assertEquals(listOf(DOWN to 0L, DOWN to 1L, UP to 1L), actions())
        clock.advance(90)
        assertEquals(listOf(DOWN to 0L, DOWN to 1L, UP to 1L, UP to 0L), actions())
        assertEquals(90L, sent.last().first)
    }

    @Test fun zeroHoldPassesThrough() {
        val h = hold(0)
        h.down(ev(DOWN, 0, 0))
        assertFalse(h.isHolding)
        h.event(ev(UP, 0, 30), last = true)
        assertEquals(listOf(DOWN to 0L, UP to 0L), actions())
        assertEquals(0, h.discard())
    }

    @Test fun lateThirdFingerIsNotHeld() {
        val h = hold()
        h.down(ev(DOWN, 0, 0))
        clock.advance(60)
        assertFalse(h.isHolding)
        assertEquals(0, h.discard()) // TouchRouter 는 이때 CANCEL·UP 으로 거둔다
        assertEquals(1, sent.size)
    }

    /** 세 손가락 메뉴를 끄면 붙잡기 0 — 다음 터치부터 DOWN 이 그 자리에서 간다. 앞 터치의 남은 UP 은 먼저. */
    @Test fun turningHoldOffAppliesFromNextTouch() {
        val h = hold()
        h.down(ev(DOWN, 0, 0))
        clock.advance(20); h.event(ev(UP, 0, 20), last = true) // 빠른 탭: UP 은 40 에 갈 참
        h.holdMs = 0
        clock.advance(30); h.down(ev(DOWN, 0, 30))
        assertEquals(listOf(DOWN to 20L, UP to 30L, DOWN to 30L), sent.map { it.second.action to it.first })
        assertFalse(h.isHolding)
        clock.advance(35); h.event(ev(UP, 0, 35), last = true)
        assertEquals(35L, sent.last().first)
        assertEquals(UP, sent.last().second.action)
    }
}
