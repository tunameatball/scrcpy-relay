package io.github.tunameatball.scrcpyrelay.scrcpy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoCodecTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    // ffmpeg 시험 무늬(testsrc2)를 libx265 로 만든 첫 패킷의 VPS·SPS·PPS(웹 pure.test.ts 와 같다)
    private val sets = hex("0000000140010c01ffff016000000300900000030000030078ba024000000001420101016000000300900000030000030078a00280802d165ba4a4c2f0168080000003008000001e0400000001" + "4401c073c189")
    private fun with(nal: String) = sets + hex("00000001" + nal + "05")

    @Test fun h265() {
        for ((nal, key) in listOf("2601" to true, "2801" to true, "2a01" to true, "0201" to false, "4e01" to false)) assertEquals(nal, key, VideoCodec.H265.hasKey(with(nal)))
        assertEquals(true, VideoCodec.H265.hasSps(sets)); assertEquals(false, VideoCodec.H264.hasSps(sets)); assertEquals(false, VideoCodec.H264.hasKey(with("2601")))
        assertArrayEquals(sets, VideoCodec.H265.csd(with("2601"))!!.single())
        assertNull(VideoCodec.H265.csd(hex("00000001260105")))
    }

    @Test fun h264() {
        val d = hex("0000000167640028" + "0000000168ee3c80" + "000000016588")
        assertEquals(true, VideoCodec.H264.hasKey(d) && VideoCodec.H264.hasSps(d)); assertEquals(false, VideoCodec.H265.hasKey(d))
        assertEquals(listOf(8, 8), VideoCodec.H264.csd(d)!!.map { it.size })
    }

    @Test fun ids() {
        assertEquals(VideoCodec.H265, VideoCodec.of(0x68323635)); assertNull(VideoCodec.of(0))
    }
}
