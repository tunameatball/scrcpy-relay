package io.github.tunameatball.scrcpyrelay

import io.github.tunameatball.scrcpyrelay.scrcpy.ScrcpyServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatencyOptsTest {
    @Test fun parseDebugChangesOnlyNamed() {
        val base = LatencyOpts(encOptions = "a=1")
        val o = LatencyOpts.parseDebug(base.copy(spsPatch = true), "render=immediate; sps=off")
        assertFalse(o.renderLatest); assertFalse(o.spsPatch); assertTrue(o.qtiRate); assertEquals("a=1", o.encOptions)
        assertEquals("", LatencyOpts.parseDebug(base, "enc=off").encOptions)
        assertEquals("bitrate-mode=2,max-bframes=0", LatencyOpts.parseDebug(base, "enc=bitrate-mode=2,max-bframes=0").encOptions)
        assertEquals(LatencyOpts.DEFAULT_ENC_OPTIONS, LatencyOpts.parseDebug(base, "enc=default").encOptions)
        assertFalse(LatencyOpts.parseDebug(base, "rate=off").qtiRate)
        assertEquals("", base.withoutEnc().encOptions)
    }

    @Test fun ladderDropsRiskiestFirst() {
        assertEquals(listOf(listOf("low_latency", "qti_vendor", "operating_rate"), listOf("low_latency", "operating_rate"),
            listOf("low_latency"), emptyList<String>()), DecoderLadder.steps(qti = true, qtiRate = true))
        assertEquals(listOf(listOf("low_latency", "qti_vendor", "priority"), listOf("low_latency", "priority"),
            listOf("low_latency"), emptyList<String>()), DecoderLadder.steps(qti = true, qtiRate = false))
        assertEquals(listOf(listOf("low_latency", "priority"), listOf("low_latency"), emptyList<String>()),
            DecoderLadder.steps(qti = false, qtiRate = true))
    }

    @Test fun lowLatencyVariant() {
        assertEquals("c2.qti.avc.decoder.low_latency", DecoderLadder.preferLowLatency(listOf("c2.qti.avc.decoder", "c2.qti.avc.decoder.low_latency")))
        assertEquals(null, DecoderLadder.preferLowLatency(listOf("c2.android.avc.decoder")))
    }

    @Test fun preDecoderOnByDefaultAndSwitchable() {
        assertTrue(LatencyOpts().preDecoder)
        assertFalse(LatencyOpts.parseDebug(LatencyOpts(), "pre=off").preDecoder)
        assertTrue(LatencyOpts.parseDebug(LatencyOpts(preDecoder = false), "pre=on").preDecoder)
    }

}
