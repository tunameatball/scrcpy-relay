package io.github.tunameatball.scrcpyrelay.input

import io.github.tunameatball.scrcpyrelay.input.AutoKeyboard.Act
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 포커스 알림 → 앱 키보드 칸 저절로 열고 닫기. */
class AutoKeyboardTest {
    private fun f(focus: Int, show: Int, sid: Int, kind: String = "text") = AutoKeyboard.Focus(focus == 1, show == 1, kind, 6, sid)

    @Test fun parse() {
        assertEquals(f(1, 1, 3), AutoKeyboard.parse("ime=up focus=1 show=1 kind=text action=6 sid=3"))
        assertNull(AutoKeyboard.parse("ime=down"))
        assertNull(AutoKeyboard.parse("ime=up")) // ① 중계기(포커스 칸 없음)
        assertEquals(AutoKeyboard.Focus(false, false, "none", 0, 0), AutoKeyboard.parse("ime=up focus=0 show=0 kind=none action=0 sid=0 extra=1"))
    }

    /** 앱 채팅칸 → 열기, 글 넣고 Enter 로 창이 닫히면 → 늦춰 닫기. */
    @Test fun openThenCloseWhenFieldLeaves() {
        val a = AutoKeyboard()
        assertEquals(Act.NONE, a.onInfo(f(0, 0, 0), dockOpen = false))
        assertEquals(Act.OPEN, a.onInfo(f(1, 1, 1), dockOpen = false))
        assertEquals(Act.NONE, a.onInfo(f(1, 1, 1), dockOpen = true)) // 같은 칸 다시 알림
        assertEquals(Act.CLOSE_LATER, a.onInfo(f(0, 0, 1), dockOpen = true))
        assertTrue(a.closeDue(dockOpen = true))
    }

    /** 닫기를 기다리는 사이 다시 입력칸(다이얼로그를 다시 그림)이면 닫지 않는다. */
    @Test fun reopenWithinDelayKeepsOpen() {
        val a = AutoKeyboard()
        a.onInfo(f(1, 1, 1), false)
        a.onInfo(f(1, 0, 1), true)
        a.onInfo(f(1, 1, 2), true)
        assertFalse(a.closeDue(dockOpen = true))
    }

    /** 사용자가 [키보드] 로 연 칸은 저절로 닫지 않는다. */
    @Test fun userOpenedStays() {
        val a = AutoKeyboard()
        a.userOpened()
        assertEquals(Act.NONE, a.onInfo(f(1, 1, 1), dockOpen = true))
        assertEquals(Act.NONE, a.onInfo(f(0, 0, 1), dockOpen = true))
        assertFalse(a.closeDue(true))
    }

    /** 사용자가 닫은 뒤 같은 칸이 다시 원하면(새 sid) 다시 연다. 입력기 길이 끊긴 것만으로는 닫지 않는다. */
    @Test fun newSidReopensAndLinkDownKeeps() {
        val a = AutoKeyboard()
        assertEquals(Act.OPEN, a.onInfo(f(1, 1, 1), false))
        a.closed()
        assertEquals(Act.NONE, a.onInfo(f(1, 1, 1), false)) // 같은 sid: 사용자가 닫은 것을 존중
        assertEquals(Act.OPEN, a.onInfo(f(1, 1, 2), false))
        assertEquals(Act.NONE, a.onInfo(null, true))
    }

    @Test fun kinds() {
        assertEquals(0x81, AutoKeyboard.inputType("password"))
        assertEquals(0x2, AutoKeyboard.inputType("number"))
        assertEquals(0x80001, AutoKeyboard.inputType("text"))
    }
}

/** 가로 밀어 올리기: 입력기 띠 윗변을 칸 바로 위로. */
class PanTest {
    @Test fun panToImeTop() {
        // 영상 0..1080, 칸 윗변 400, 틈 20 → 띠 윗변(0.9 → 972)을 380 에: 592 올림.
        assertEquals(592, AutoKeyboard.panPx(0, 1080, 400, 20, 0.9f))
        // 모르면 아랫변(1080)을 380 에: 700.
        assertEquals(700, AutoKeyboard.panPx(0, 1080, 400, 20, null))
        // 칸이 영상 아래에 있으면 올리지 않는다.
        assertEquals(0, AutoKeyboard.panPx(0, 1080, 2000, 20, 0.9f))
        assertEquals(AutoKeyboard.Focus(true, true, "text", 6, 3, 650, 720), AutoKeyboard.parse("ime=up focus=1 show=1 kind=text action=6 sid=3 ime_top=650 disp_h=720"))
        assertEquals(650f / 720, AutoKeyboard.parse("ime=up focus=1 show=1 kind=text action=6 sid=3 ime_top=650 disp_h=720")!!.imeTopRatio!!, 1e-6f)
        assertNull(AutoKeyboard.parse("ime=up focus=1 show=1 kind=text action=6 sid=3 ime_top=0 disp_h=0")!!.imeTopRatio)
    }
}
