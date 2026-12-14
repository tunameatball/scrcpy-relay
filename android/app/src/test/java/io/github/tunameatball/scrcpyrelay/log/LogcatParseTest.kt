package io.github.tunameatball.scrcpyrelay.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogcatParseTest {
    @Test
    fun parsesThreadtimeAndSkipsOwnTags() {
        val codec = "12-08 13:24:15.609  9852  9901 W CCodecBufferChannel: [c2.qti.avc.decoder#123] Ignoring stale input buffer done callback"
        val e = LogcatParse.parse(codec)!!
        assertEquals('W', e.level)
        assertEquals("CCodecBufferChannel", e.tag)
        assertTrue(e.message.startsWith("[c2.qti.avc.decoder"))
        assertFalse(LogcatParse.isOwn(codec))
        assertTrue(LogcatParse.isOwn("12-08 13:24:15.700  9852  9852 W RV.Upload: fail seq=3"))
        assertTrue(LogcatParse.isOwn("12-08 13:24:15.700  9852  9852 E RV.Crash: boom"))
        // RV. 머리의 태그는 예외 스택 줄까지 모두 빠진다.
        assertTrue(LogcatParse.isOwn("12-08 14:15:43.100 14205 14300 W RV.Connect: fail stage=reach"))
        assertTrue(LogcatParse.isOwn("12-08 14:15:43.101 14205 14300 W RV.Connect: \tat java.net.Socket.connect(Socket.java:646)"))
        // 머리 없는 같은 이름은 남의 줄이다.
        assertFalse(LogcatParse.isOwn("12-08 13:24:15.700  9852  9852 W Connect : someone else"))
        assertNull(LogcatParse.parse("--------- beginning of main"))
    }
}
