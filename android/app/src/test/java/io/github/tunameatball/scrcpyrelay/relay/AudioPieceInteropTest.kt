package io.github.tunameatball.scrcpyrelay.relay

import io.github.tunameatball.scrcpyrelay.scrcpy.VideoPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * 중계기의 진짜 PieceAudio(Go, klauspost RS)가 만든 조각(relay/internal/proto/piece_fixture_test.go → protocol/audio_pieces.bin)을 앱 AudioAssembler 가
 * 되살리는지(0.6.0, 실기기 raw 에서 aud_udp_recovered_n 이 늘 0 이던 것을 끝까지 확인). raw 1024샘플 = 4096B → 데이터 4 + 패리티 1.
 */
class AudioPieceInteropTest {
    private val packets: List<ByteArray> = run {
        val b = ByteBuffer.wrap(java.io.File("../../protocol/audio_pieces.bin").readBytes())
        buildList { while (b.hasRemaining()) { val n = b.short.toInt() and 0xffff; add(ByteArray(n).also { b.get(it) }) } }
    }
    private fun seqOf(p: ByteArray) = ByteBuffer.wrap(p, 8, 4).int
    private fun pieceOf(p: ByteArray) = p[28].toInt()
    private fun pcm(seq: Int) = ByteArray(4096) { (it * 7 + seq).toByte() }
    private fun feed(a: AudioAssembler, p: ByteArray) = a.onPiece(RelayProtocol.AudioPiece(p, p.size))

    @Test fun goPiecesRecoverEachSingleLoss() {
        assertEquals(40, packets.size) // 8 프레임 × 5
        val out = mutableListOf<VideoPacket>()
        val a = AudioAssembler { out += it }
        for (p in packets) if (pieceOf(p) != (seqOf(p) - 1) % 5) feed(a, p) // 프레임마다 다른 조각 하나를 버린다(0~4번, 4번은 패리티)
        assertEquals(8, out.size)
        out.forEachIndexed { i, pk -> assertArrayEquals(pcm(i + 1), (pk as VideoPacket.Frame).data) }
        // seq 1→0번, 2→1번, 3→2번, 4→3번, 5→4번(패리티), 6→0번, 7→1번, 8→2번: 데이터 조각을 잃은 프레임 7개
        assertEquals(7, a.recovered)
        assertEquals(0, a.lost)
    }

    /** 무작위(독립) 2% 손실이면 잃은 프레임 대부분이 되살아나야 한다. 같은 프레임을 seq 만 바꿔 2000개 흘린다. */
    @Test fun goPiecesRandomLossMostlyRecovered() {
        val rnd = java.util.Random(7)
        val a = AudioAssembler { }
        var dropped = 0
        for (k in 0 until 250) for (p in packets) {
            val c = p.copyOf()
            ByteBuffer.wrap(c, 8, 4).putInt(seqOf(p) + k * 8)
            if (rnd.nextDouble() < 0.02) { dropped++; continue }
            feed(a, c)
        }
        assertTrue("dropped=$dropped", dropped > 100)
        assertTrue("recovered=${a.recovered} lost=${a.lost}", a.recovered > 5 * a.lost)
        assertEquals(a.lost, a.lostWhole + a.lostPartial)
    }

    /** 한 프레임의 조각 다섯을 몰아 잃으면(묶음째) 되살릴 수 없고 lost_whole 로 센다. */
    @Test fun burstLossCountsWhole() {
        val a = AudioAssembler { }
        for (p in packets) if (seqOf(p) != 4) feed(a, p)
        assertEquals(1, a.lost); assertEquals(1, a.lostWhole); assertEquals(0, a.recovered)
    }
}
