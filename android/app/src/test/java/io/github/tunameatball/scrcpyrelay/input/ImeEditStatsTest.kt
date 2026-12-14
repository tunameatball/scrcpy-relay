package io.github.tunameatball.scrcpyrelay.input

import org.junit.Assert.assertEquals
import org.junit.Test

class ImeEditStatsTest {
    @Test fun diffSinceOpen() {
        val s0 = ImeEditStats.snap()
        repeat(3) { ImeEditStats.viaIme.incrementAndGet() }
        ImeEditStats.fallback.incrementAndGet()
        repeat(2) { ImeEditStats.composeDrop.incrementAndGet() }
        assertEquals("via_ime_n=3 fallback_n=1 compose_drop_n=2", ImeEditStats.fieldsSince(s0))
        assertEquals("via_ime_n=0 fallback_n=0 compose_drop_n=0", ImeEditStats.fieldsSince(ImeEditStats.snap()))
    }
}
