package io.github.tunameatball.scrcpyrelay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppForegroundTest {
    @Test fun countsVisibleScreens() {
        val f = AppForeground()
        assertFalse(f.inForeground)
        f.onStart() // 첫 화면
        assertTrue(f.inForeground)
        // 보기 화면을 열고(겹침) 첫 화면이 멈춘다: 늘 하나 이상 보인다
        f.onStart(); f.onStop()
        assertTrue(f.inForeground)
        // 홈으로
        f.onStop()
        assertFalse(f.inForeground)
        // 짝 없는 onStop 이 와도 음수가 되지 않는다
        f.onStop()
        f.onStart()
        assertTrue(f.inForeground)
    }
}
