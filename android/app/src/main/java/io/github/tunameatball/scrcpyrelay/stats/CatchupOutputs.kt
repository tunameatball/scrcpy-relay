package io.github.tunameatball.scrcpyrelay.stats

/**
 * 따라잡는 동안의 디코더 출력 버퍼: [GopCatchup] 이 거른 것 가운데 마지막 하나를 붙들고, 쉼이 되면 그린다(규칙 4).
 * 출력마다 [show](그려서 돌려줌)와 [discard](그리지 않고 돌려줌) 가운데 하나를 꼭 한 번 부른다. 디코더를 끝낼 때 붙들고 있던 것은
 * 돌려주지 않는다: MediaCodec.stop 이 모든 버퍼를 거두고, 그 뒤에 돌려주면 IllegalStateException 이다.
 *
 * 디코더 출력 스레드에서만 쓴다(디코더마다 하나). 새 영상이면 다른 스레드가 [GopCatchup.reset] 을 부른다: 그 뒤 [onIdle] 은 앞 영상의
 * 붙든 것을 그리지 않고 돌려준다. 안드로이드 없이 시험한다(CatchupOutputsTest).
 */
class CatchupOutputs(
    private val catchup: GopCatchup,
    private val show: (index: Int, ptsUs: Long) -> Unit,
    private val discard: (index: Int, ptsUs: Long) -> Unit,
) {
    private var heldIndex = -1
    private var heldPts = 0L

    /** 출력 하나: 그리거나 붙든다. 그렸으면 true. [count] 는 [GopCatchup.draw] 와 같다. */
    fun onOutput(index: Int, ptsUs: Long, nowMs: Double, count: Int = 1): Boolean {
        val draw = catchup.draw(ptsUs, nowMs, count)
        dropHeld() // 새 출력이 왔으니 붙든 것은 그릴 일이 없다
        if (draw) show(index, ptsUs) else { heldIndex = index; heldPts = ptsUs }
        return draw
    }

    /** 새 출력이 없을 때마다(20ms) 부른다. */
    fun onIdle(nowMs: Double) {
        if (heldIndex < 0) return
        if (catchup.idle(nowMs)) {
            val i = heldIndex
            heldIndex = -1
            show(i, heldPts)
        } else if (!catchup.holding) dropHeld()
    }

    private fun dropHeld() {
        val i = heldIndex
        if (i < 0) return
        heldIndex = -1
        discard(i, heldPts)
    }
}
