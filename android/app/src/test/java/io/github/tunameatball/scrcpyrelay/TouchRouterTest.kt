package io.github.tunameatball.scrcpyrelay

import org.junit.Assert.assertEquals
import org.junit.Test

class TouchRouterTest {
    /** 세 손가락 손짓 결과(`Gesture triple … result=`). 문턱: 탭 500ms, 두 탭 사이 700ms. */
    @Test fun tripleResult() {
        assertEquals("first", TouchRouter.tripleResult(cancelled = false, moved = false, tapMs = 120, gapMs = -1))
        assertEquals("menu", TouchRouter.tripleResult(false, false, 120, 700))
        assertEquals("timeout", TouchRouter.tripleResult(false, false, 120, 701)) // 둘째 탭이 늦음
        assertEquals("timeout", TouchRouter.tripleResult(false, false, 501, -1)) // 탭이 김
        assertEquals("ignored", TouchRouter.tripleResult(false, true, 120, 300))
        assertEquals("ignored", TouchRouter.tripleResult(true, false, 120, 300))
    }
}
