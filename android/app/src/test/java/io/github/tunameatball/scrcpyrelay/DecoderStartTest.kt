package io.github.tunameatball.scrcpyrelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** 디코더 start 실패 뒤 같은 연결 안에서 다시 하기·소프트웨어로 내려가기, 그동안 프레임 모으기. */
class DecoderStartTest {
    @Test fun retriesThenSoftwareThenGiveUp() {
        val s = DecoderStart()
        assertTrue(s.canTry(0))
        assertEquals(DecoderStart.Step.Retry(200), s.onFail(1_000))
        assertFalse(s.canTry(1_199)); assertTrue(s.canTry(1_200))
        assertEquals(150L, s.waitMs(1_050)); assertEquals(0L, s.waitMs(1_300))
        assertEquals(DecoderStart.Step.Retry(500), s.onFail(1_200))
        assertFalse(s.canTry(1_699)); assertTrue(s.canTry(1_700))
        assertEquals(DecoderStart.Step.Retry(1_000), s.onFail(1_700))
        assertFalse(s.canTry(2_699))
        // 넷째 하드웨어 실패: 바로 소프트웨어.
        assertEquals(DecoderStart.Step.Software, s.onFail(2_700))
        assertTrue(s.software); assertTrue(s.canTry(2_700))
        assertEquals(4, s.hwFails)
        // 소프트웨어도 실패하면 세션을 끝낸다.
        assertEquals(DecoderStart.Step.GiveUp, s.onFail(2_701))
    }

    @Test fun whyFromCodecError() {
        assertEquals("no_memory", DecoderStart.why(DecoderStart.ERROR_INSUFFICIENT_RESOURCE, null))
        assertEquals("reclaimed", DecoderStart.why(DecoderStart.ERROR_RECLAIMED, ""))
        assertEquals("start_error", DecoderStart.why(0, ""))
        assertEquals("start_error", DecoderStart.why(null, null))
        assertEquals("no_memory", DecoderStart.why(null, "debug_fault NO_MEMORY"))
    }

    @Test fun pickSoftware() {
        // 흔한 목록 꼴: 하드웨어가 앞, AOSP 소프트웨어가 뒤.
        assertEquals("c2.android.avc.decoder", DecoderStart.pickSoftware(listOf("c2.qti.avc.decoder", "c2.qti.avc.decoder.low_latency", "c2.android.avc.decoder", "OMX.google.h264.decoder")))
        assertEquals("OMX.google.h264.decoder", DecoderStart.pickSoftware(listOf("OMX.qcom.video.decoder.avc", "OMX.google.h264.decoder")))
        assertEquals("c2.android.h264.decoder", DecoderStart.pickSoftware(listOf("c2.goldfish.h264.decoder", "c2.android.avc.decoder.secure", "c2.android.h264.decoder")))
        assertNull(DecoderStart.pickSoftware(listOf("c2.goldfish.h264.decoder", "c2.android.avc.decoder.secure")))
        assertNull(DecoderStart.pickSoftware(listOf("c2.qti.avc.decoder")))
    }

    @Test fun pendingKeepsFromLastKeyframe() {
        val g = PendingGop<String>()
        assertFalse(g.add("p0", startsGop = false, size = 10)) // 키프레임 전: 버림
        assertTrue(g.add("k1", startsGop = true, size = 100))
        assertTrue(g.add("p1", startsGop = false, size = 10))
        assertTrue(g.add("k2", startsGop = true, size = 100)) // 새 키프레임: 앞 GOP 를 버리고 여기부터
        assertTrue(g.add("p2", startsGop = false, size = 10))
        assertEquals("k2", g.first())
        assertEquals(listOf("k2", "p2"), g.drain())
        assertEquals(0, g.size)
        assertEquals(1, g.dropped)
    }

    @Test fun pendingOverflowWaitsForNextKeyframe() {
        val g = PendingGop<Int>(maxFrames = 3)
        assertTrue(g.add(0, true, 1)); assertTrue(g.add(1, false, 1)); assertTrue(g.add(2, false, 1))
        assertFalse(g.add(3, false, 1)) // 넘침: 비운다
        assertEquals(1, g.overflows)
        assertFalse(g.add(4, false, 1)) // 다음 키프레임까지 버린다
        assertTrue(g.add(5, true, 1))
        assertEquals(listOf(5), g.drain())
        val b = PendingGop<Int>(maxBytes = 150)
        assertTrue(b.add(0, true, 100))
        assertFalse(b.add(1, false, 60))
    }

    @Test fun faultFailsFirstN() {
        val counter = AtomicInteger(0)
        val f = DecoderFault.failFirst(2, counter)
        repeat(2) { val e = runCatching { f.beforeStart() }.exceptionOrNull(); assertEquals("debug_fault NO_MEMORY", e?.message) }
        f.beforeStart() // 셋째부터는 지나간다
        DecoderFault.NONE.beforeStart()
    }
}
