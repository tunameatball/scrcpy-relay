package io.github.tunameatball.scrcpyrelay

import android.view.View
import android.view.WindowInsets

/**
 * 넓은 창(태블릿·폰 가로·펼친 폴더블) 배치(0.6.5). 양식·목록 화면의 내용 열은 [MAX_CONTENT_DP] 로 묶고 가운데에 둔다
 * (Material 3 적응형 배치: 한 칸 양식은 읽기 좋은 폭을 넘기지 않는다). 앱 바는 창 폭 그대로다.
 */
object Adaptive {
    /** 내용 열의 최대 폭. 칸·버튼이 한눈에 읽히는 폭(폰 세로 360~412dp 의 1.5배 안팎). */
    const val MAX_CONTENT_DP = 640

    /**
     * [v] 의 내용 폭을 [maxDp] 로 묶는다: 창이 넓으면 양옆 여백을 늘려 가운데에 두고, 좁으면 원래 여백 그대로.
     * 창 크기가 바뀌면(돌리기·접기·여러 창) 다시 맞춘다. 같은 [maxDp] 를 쓴 이웃 덩어리끼리 왼쪽 끝이 맞는다.
     */
    fun limitWidth(v: View, maxDp: Int = MAX_CONTENT_DP) {
        val baseStart = v.paddingStart
        val baseEnd = v.paddingEnd
        val max = (maxDp * v.resources.displayMetrics.density).toInt()
        fun fit(width: Int) {
            if (width <= 0) return
            // 남는 폭의 반을 양옆에. 원래 여백보다 작아지지 않게(좁은 창은 원래 그대로).
            val extra = ((width - max) / 2).coerceAtLeast(0)
            val start = maxOf(baseStart, extra)
            val end = maxOf(baseEnd, extra)
            if (v.paddingStart != start || v.paddingEnd != end) v.setPaddingRelative(start, v.paddingTop, end, v.paddingBottom)
        }
        // 첫 그리기 전에 창 폭으로 한 번(깜빡임 없게), 그 뒤 배치될 때마다 실제 폭으로(가장자리 여백·노치가 나중에 들어와도 맞게).
        // 여백이 이미 맞으면 아무것도 하지 않아 배치가 되풀이되지 않는다.
        fit((v.resources.configuration.screenWidthDp * v.resources.displayMetrics.density).toInt())
        v.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ -> fit(r - l) }
    }

    /** 높이가 낮은 창의 경계. 이보다 낮으면 아래 고정 영역을 내용과 함께 스크롤한다(Material 3 의 compact 높이 480dp). */
    const val SHORT_HEIGHT_DP = 480

    fun isShort(res: android.content.res.Resources): Boolean = res.configuration.screenHeightDp < SHORT_HEIGHT_DP

    /** 가장자리 여백으로 피할 것: 시스템 막대와 화면 구멍·노치(가로 폰에서 글자를 가리지 않게). */
    val SAFE: Int = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
}
