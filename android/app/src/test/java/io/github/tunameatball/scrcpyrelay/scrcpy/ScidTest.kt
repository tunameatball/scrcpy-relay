package io.github.tunameatball.scrcpyrelay.scrcpy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ScidTest {
    @Test
    fun prefixIsStablePerDeviceAndHex() {
        assertEquals(ScrcpyServer.devicePrefix("a1b2c3d4e5f60718"), ScrcpyServer.devicePrefix("a1b2c3d4e5f60718"))
        assertEquals(4, ScrcpyServer.prefixHex(ScrcpyServer.devicePrefix("x")).length)
        assertEquals("0000abcd", ScrcpyServer.scidHex(0xabcd))
    }

    /** 중계기 공유 서버 접두(0x7fff)는 기기 접두가 되지 않는다(0.5.x 앱의 killOwn 이 공유 서버를 건드리지 않게, 0.6.0). */
    @Test
    fun neverSharedPrefix() {
        repeat(200_000) { i -> assertNotEquals(ScrcpyServer.SHARED_PREFIX, ScrcpyServer.devicePrefix("id-$i")) }
    }
}
