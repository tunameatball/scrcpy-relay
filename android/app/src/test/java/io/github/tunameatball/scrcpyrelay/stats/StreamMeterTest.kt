package io.github.tunameatball.scrcpyrelay.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamMeterTest {
    private val ms = 1_000_000L

    private fun field(line: String, k: String) = Regex("""(?:^| )$k=(\S+)""").find(line)!!.groupValues[1]

    /** 시계 차이(도착이 pts 보다 5초 뒤)는 기준에 들어가 지워지고, 늦게 온 프레임만 지연으로 남는다. */
    @Test fun delayRemovesClockOffsetAndCountsLate() {
        val m = StreamMeter()
        val skew = 5_000 * ms
        var pts = 0L
        repeat(19) { i -> m.onPacket(pts, skew + pts * 1000 + 10 * ms, 1000, key = i == 0, keyFlag = false); pts += 16_667 }
        m.onPacket(pts, skew + pts * 1000 + 160 * ms, 1000, key = false, keyFlag = false) // 150ms 늦음
        val w = m.windowFields()
        assertEquals("0.0", field(w, "delay_p50_ms"))
        assertEquals("150.0", field(w, "delay_max_ms"))
        assertEquals("5.0", field(w, "late100_pct"))
        assertEquals("1", field(w, "kf_n"))
        assertEquals("-", field(w, "disp_p50_ms"))
        val s = m.summaryFields()
        assertEquals("1", field(s, "late100_n"))
        assertEquals("150", field(s, "delay_max_ms"))
    }

    /** 프레임이 안 오는 동안(정지 화면)은 표본이 없다: 뒤에 온 프레임은 pts 도 그만큼 뒤라 지연이 0 이다. */
    @Test fun idleScreenIsNotDelay() {
        val m = StreamMeter()
        m.onPacket(0, 0, 100, key = true, keyFlag = true)
        m.onPacket(3_000_000, 3_000 * ms, 100, key = false, keyFlag = false)
        assertEquals("0.0", field(m.windowFields(), "delay_max_ms"))
    }

    @Test fun keyframesAndStallFields() {
        val m = StreamMeter()
        assertEquals("since_key_ms=- key_bytes=- end_is_key=false", m.stallKeyFields(0, false))
        m.onPacket(0, 1_000 * ms, 50_000, key = true, keyFlag = false)
        m.onPacket(16_000, 1_016 * ms, 3_000, key = false, keyFlag = false)
        m.onPacket(10_000_000, 11_000 * ms, 60_000, key = true, keyFlag = true)
        assertEquals("since_key_ms=300 key_bytes=60000 end_is_key=true", m.stallKeyFields(11_300 * ms, true))
        val w = m.windowFields()
        assertEquals("60000", field(w, "frame_max_bytes"))
        assertEquals("2", field(w, "kf_n"))
        assertEquals("10000", field(w, "kf_gap_ms"))
        assertEquals("0", field(m.windowFields(), "kf_n")) // 창은 비워진다
        val s = m.summaryFields()
        assertEquals("1", field(s, "kf_flag_n"))
        assertEquals("10000", field(s, "kf_gap_avg_ms"))
        m.resetTimeline()
        assertTrue(m.stallKeyFields(20_000 * ms, false).startsWith("since_key_ms=-"))
    }

    @Test fun decodeToDisplay() {
        val m = StreamMeter()
        m.onDecoderInput(1, 0)
        m.onDecoderInput(2, 10 * ms)
        m.onRendered(1, 30 * ms, 31 * ms)
        m.onRendered(2, 50 * ms, 52 * ms)
        m.onRendered(99, 60 * ms, 60 * ms) // 모르는 pts 는 버린다
        val w = m.windowFields()
        assertEquals("30.0", field(w, "disp_p50_ms"))
        assertEquals("40.0", field(w, "disp_max_ms"))
        assertEquals("2", field(w, "disp_n"))
        assertEquals("2", field(m.summaryFields(), "disp_n"))
        assertEquals("render", field(m.summaryFields(), "disp_clock"))
        // 콜백 시각이 다른 시계(에뮬레이터)면 콜백이 온 시각으로 잰다.
        m.onDecoderInput(3, 100 * ms)
        m.onRendered(3, 1_389_025_241_000 * ms, 130 * ms)
        assertEquals("30.0", field(m.windowFields(), "disp_max_ms"))
        assertEquals("mixed", field(m.summaryFields(), "disp_clock"))
    }

    @Test fun fieldListsMatchLines() {
        val m = StreamMeter()
        fun keys(line: String) = Regex("""(\w+)=""").findAll(line).map { it.groupValues[1] }.toList()
        assertEquals(StreamMeter.WINDOW_FIELDS, keys(m.windowFields()))
        assertEquals(StreamMeter.SUMMARY_FIELDS, keys(m.summaryFields()))
    }
}
