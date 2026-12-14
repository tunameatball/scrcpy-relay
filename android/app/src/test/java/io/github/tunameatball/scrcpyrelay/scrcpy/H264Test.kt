package io.github.tunameatball.scrcpyrelay.scrcpy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class H264Test {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    // Redroid 가 보내는 꼴: SPS, PPS, SEI, IDR 이 한 패킷에
    private val inline = b(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 0, 1, 0x68, 3, 0, 0, 1, 0x06, 9, 0, 0, 0, 1, 0x65, 7, 7)

    @Test
    fun splitsMixedStartCodes() {
        assertEquals(listOf(7, 8, 6, 5), H264.split(inline).map { it.type })
    }

    @Test
    fun extractsParameterSetsWithStartCodes() {
        val (sps, pps) = H264.parameterSets(inline)!!
        assertArrayEquals(b(0, 0, 0, 1, 0x67, 1, 2), sps)
        assertArrayEquals(b(0, 0, 0, 1, 0x68, 3), pps)
    }

    @Test
    fun plainSliceHasNoParameterSets() {
        val slice = b(0, 0, 0, 1, 0x41, 5, 5)
        assertEquals(listOf(1), H264.split(slice).map { it.type })
        assertNull(H264.parameterSets(slice))
    }
}
