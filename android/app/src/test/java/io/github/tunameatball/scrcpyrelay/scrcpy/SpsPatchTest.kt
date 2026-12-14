package io.github.tunameatball.scrcpyrelay.scrcpy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpsPatchTest {
    /** 시험용 SPS 를 비트로 짓는다. */
    private fun sps(profile: Int, numRef: Int, vui: (SpsPatch.BitWriter) -> Unit = { it.u(1, 0) }, poc: Int = 0): ByteArray {
        val w = SpsPatch.BitWriter()
        w.u(8, profile); w.u(8, 0); w.u(8, 31)
        w.ue(0) // sps id
        if (profile == 100) {
            w.ue(1); w.ue(0); w.ue(0); w.u(1, 0)
            w.u(1, 1) // scaling matrix 있음
            repeat(8) { i -> if (i == 0) { w.u(1, 1); repeat(16) { w.se(if (it == 0) 3 else 0) } } else w.u(1, 0) }
        }
        w.ue(0) // log2_max_frame_num_minus4
        w.ue(poc)
        if (poc == 0) w.ue(2)
        if (poc == 1) { w.u(1, 0); w.se(-1); w.se(2); w.ue(2); w.se(5); w.se(-3) }
        w.ue(numRef)
        w.u(1, 0)
        w.ue(95); w.ue(44) // 1536x720
        w.u(1, 1); w.u(1, 1)
        w.u(1, 1); repeat(4) { w.ue(it) } // 잘라내기
        vui(w)
        w.trailing()
        return byteArrayOf(0x67) + SpsPatch.escape(w.toByteArray())
    }

    private fun vuiWithTimingAndHrd(restriction: Boolean) = { w: SpsPatch.BitWriter ->
        w.u(1, 1) // vui 있음
        w.u(1, 1); w.u(8, 255); w.u(16, 4); w.u(16, 3) // aspect 255
        w.u(1, 0)
        w.u(1, 1); w.u(3, 5); w.u(1, 1); w.u(1, 1); w.u(8, 1); w.u(8, 1); w.u(8, 1)
        w.u(1, 0)
        w.u(1, 1); w.u(32, 1); w.u(32, 120); w.u(1, 0) // timing
        w.u(1, 1); w.ue(0); w.u(4, 2); w.u(4, 3); w.ue(1000); w.ue(2000); w.u(1, 1); repeat(4) { w.u(5, 23) } // nal hrd
        w.u(1, 0)
        w.u(1, 0) // low_delay
        w.u(1, 0) // pic_struct
        if (restriction) { w.u(1, 1); w.u(1, 1); w.ue(2); w.ue(1); w.ue(16); w.ue(16); w.ue(4); w.ue(16) } else w.u(1, 0)
    }

    private fun check(orig: ByteArray, numRef: Int) {
        val r = SpsPatch.patch(orig)
        assertEquals(numRef, r.numRefFrames)
        // 고친 SPS 를 다시 읽으면 바꾼 두 값이 보이고, 한 번 더 고쳐도 같다(나머지 비트가 그대로 옮겨졌다).
        val again = SpsPatch.patch(r.nal)
        assertTrue(again.hadVui && again.hadRestriction)
        assertEquals(0, again.oldReorder)
        assertEquals(numRef, again.oldMaxDecBuffering)
        assertArrayEquals(r.nal, again.nal)
    }

    @Test fun baselineWithoutVuiGetsRestriction() {
        val orig = sps(66, 1)
        val r = SpsPatch.patch(orig)
        assertFalse(r.hadVui)
        check(orig, 1)
    }

    @Test fun highProfileWithScalingAndPocType1() {
        check(sps(100, 2, poc = 1), 2)
    }

    @Test fun vuiWithHrdKeepsFieldsAndReplacesRestriction() {
        val orig = sps(100, 3, vuiWithTimingAndHrd(restriction = true))
        val r = SpsPatch.patch(orig)
        assertTrue(r.hadRestriction)
        assertEquals(4, r.oldReorder)
        assertEquals(16, r.oldMaxDecBuffering)
        check(orig, 3)
        // 앞 다섯 값이 기본값과 같으면, 원래 restriction 이 있든 없든 결과가 같다(앞쪽 비트가 그대로 옮겨졌다).
        val same = SpsPatch.patch(sps(100, 3, vuiWithTimingAndHrd(restriction = false)))
        assertFalse(same.hadRestriction)
        assertArrayEquals(r.nal, same.nal)
    }

    @Test fun emulationPreventionRoundTrip() {
        val raw = byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 2, 5, 0, 0)
        val esc = SpsPatch.escape(raw)
        assertArrayEquals(byteArrayOf(0, 0, 3, 0, 0, 3, 0, 1, 0, 0, 3, 2, 5, 0, 0), esc)
        assertArrayEquals(raw, SpsPatch.unescape(esc, 0))
    }

    @Test fun expGolomb() {
        val w = SpsPatch.BitWriter()
        listOf(0, 1, 2, 7, 255, 65_535).forEach(w::ue)
        listOf(0, 1, -1, 17, -40).forEach(w::se)
        w.trailing()
        val r = SpsPatch.BitReader(w.toByteArray())
        assertEquals(listOf(0, 1, 2, 7, 255, 65_535), List(6) { r.ue() })
        assertEquals(listOf(0, 1, -1, 17, -40), List(5) { r.se() })
    }

    @Test fun packetSpsIsReplacedOthersKept() {
        val s = sps(66, 1)
        val pkt = byteArrayOf(0, 0, 0, 1) + s + byteArrayOf(0, 0, 0, 1, 0x68, 0x11, 0, 0, 1, 0x65, 0x22, 0x33)
        val out = SpsPatch.patchPacket(pkt) { SpsPatch.patch(it).nal }!!
        assertEquals(listOf(7, 8, 5), H264.split(out).map { it.type })
        val nals = H264.split(out)
        assertArrayEquals(SpsPatch.patch(s).nal, out.copyOfRange(H264.headerAt(out, nals[0].start), nals[0].end))
        assertArrayEquals(pkt.copyOfRange(H264.split(pkt)[1].start, pkt.size), out.copyOfRange(nals[1].start, out.size))
        assertNull(SpsPatch.patchPacket(byteArrayOf(0, 0, 1, 0x41, 1)) { it })
    }

    @Test fun hasTypeMatchesSplit() {
        val pkt = byteArrayOf(0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 0, 1, 0x65, 3)
        for (t in listOf(1, 5, 6, 7, 8)) assertEquals(H264.split(pkt).any { it.type == t }, H264.hasType(pkt, t))
    }

    /** 실제 Redroid SPS(OMX.redroid.h264.encoder, 1536x720, EncoderOptionsLiveTest). */
    @Test fun realRedroidSps() {
        val hex = "674d4c20965403002dd80880000003008000001e47840215"
        val nal = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val r = SpsPatch.patch(nal)
        check(nal, r.numRefFrames)
        // Redroid 인코더는 이미 순서 바꿈 0·버퍼 1 을 적어 보낸다: 패치해도 바이트가 같다(그래서 기본은 끔).
        assertEquals(0, r.oldReorder)
        assertEquals(1, r.oldMaxDecBuffering)
        assertArrayEquals(nal, r.nal)
    }
}
