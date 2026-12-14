package io.github.tunameatball.scrcpyrelay.relay

import io.github.tunameatball.scrcpyrelay.scrcpy.VideoPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/** 앱 쪽 샤드 만들기(시험용, 중계기 ShardFrame 과 같은 규칙)로 손실·순서·NACK·얼림을 본다. */
class FrameAssemblerTest {
    private val session = 0x11223345

    private fun shards(frame: Long, data: ByteArray, key: Boolean = false, head: Long = frame * 16667): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        val blocks = maxOf(1, (data.size + RelayProtocol.BLOCK_BYTES - 1) / RelayProtocol.BLOCK_BYTES)
        for (b in 0 until blocks) {
            val part = data.copyOfRange(b * RelayProtocol.BLOCK_BYTES, minOf(data.size, (b + 1) * RelayProtocol.BLOCK_BYTES))
            val nData = (part.size + 1199) / 1200
            val size = (part.size + nData - 1) / nData
            val nPar = maxOf(1, (nData * 2 + 9) / 10)
            val sh = Array(nData + nPar) { i -> ByteArray(size).also { if (i < nData) System.arraycopy(part, i * size, it, 0, minOf(size, part.size - i * size).coerceAtLeast(0)) } }
            ReedSolomon(nData, nPar).encode(sh)
            sh.forEachIndexed { i, s ->
                out += ByteBuffer.allocate(32 + size).put(1).put(0x21).putShort(if (key) 1 else 0).putInt(session).putInt(frame.toInt())
                    .put(b.toByte()).put(blocks.toByte()).put(i.toByte()).put(nData.toByte()).put(nPar.toByte()).put(0)
                    .putShort(size.toShort()).putInt(data.size).putLong(head).put(s).array()
            }
        }
        return out
    }

    private fun data(n: Int, seed: Int) = ByteArray(n) { ((it * 7 + seed) % 256).toByte() }
    private fun idr(n: Int) = byteArrayOf(0, 0, 0, 1, 0x65) + data(n, 3)
    private fun p(n: Int, seed: Int) = byteArrayOf(0, 0, 0, 1, 0x41) + data(n, seed)

    private class Rig {
        val out = mutableListOf<VideoPacket>()
        val nacks = mutableListOf<Triple<Long, Int, IntArray>>()
        val asm = FrameAssembler(sendNack = { f, b, s -> nacks += Triple(f, b, s) }, emit = { out += it })
        fun put(b: ByteArray, t: Long) = asm.onPacket(b, b.size, t)
        fun field(k: String) = Regex("""$k=(\S+)""").find(asm.totals())!!.groupValues[1]
    }

    @Test fun inOrderAndReorderedFramesComeOutInOrder() {
        val r = Rig()
        val f1 = shards(1, idr(3000), key = true); val f2 = shards(2, p(900, 1)); val f3 = shards(3, p(500, 2))
        (f2 + f1 + f3).forEach { r.put(it, 0) } // 2 가 먼저 와도 1·2·3 순서로
        assertEquals(3, r.out.size)
        assertArrayEquals(p(900, 1), (r.out[1] as VideoPacket.Frame).data)
        assertTrue(r.field("reorder_n").toInt() > 0)
    }

    @Test fun fecRecoversWithoutNack() {
        val r = Rig()
        val f = shards(1, idr(13_000), key = true)
        f.drop(2).forEach { r.put(it, 0) } // 데이터 샤드 0·1 없이(패리티 3개)
        r.asm.tick(1_000)
        assertEquals(1, r.out.size)
        assertArrayEquals(idr(13_000), (r.out[0] as VideoPacket.Frame).data)
        assertEquals("1", r.field("fec_recovered_n"))
        assertTrue(r.nacks.isEmpty())
    }

    @Test fun nackThenRecoverFromResent() {
        val r = Rig()
        val f1 = shards(1, idr(2390), key = true) // 2395B → 데이터 2·패리티 1
        r.put(f1[2], 0) // 패리티만
        r.asm.tick(31)
        assertEquals(1, r.nacks.size)
        assertArrayEquals(intArrayOf(0, 1), r.nacks[0].third)
        r.put(f1[0].also { it[3] = (it[3].toInt() or 4).toByte() }, 60) // 다시 보낸 것
        assertEquals(1, r.out.size)
        assertEquals("1", r.field("nack_recovered_n"))
    }

    @Test fun lostFrameIsDroppedAndScreenFreezesUntilKeyframe() {
        val r = Rig()
        shards(1, idr(1000), key = true).forEach { r.put(it, 0) }
        // 프레임 2 는 통째로 사라졌다. 3·4(비키)는 오고, 5 는 키프레임.
        shards(3, p(300, 3)).forEach { r.put(it, 10) }
        r.asm.tick(20) // 번호 빈틈을 본다(증거)
        r.asm.tick(31) // 순서 바뀜 여유 10ms 뒤 NACK
        assertEquals(2L, r.nacks.single().first) // 통째로 NACK
        assertEquals(0, r.nacks.single().third.size)
        shards(4, p(300, 4)).forEach { r.put(it, 50) }
        r.asm.tick(200) // NACK 뒤 120ms 안에 안 왔다 → 버린다. 3·4 는 얼림이라 안 나간다
        assertEquals(1, r.out.size)
        shards(5, idr(800), key = true).forEach { r.put(it, 400) }
        assertEquals(2, r.out.size)
        assertArrayEquals(idr(800), (r.out[1] as VideoPacket.Frame).data)
        assertEquals("1", r.field("frame_drop_incomplete_n"))
        assertTrue(r.field("frozen_loss_ms").toLong() >= 200)
    }

    /** 처음 버린 때 한 번 onLoss(그때까지 머리를 본 가장 늦은 pts) — 다시 맞추기 요청과 따라잡기 목표. */
    @Test fun lossCallbackOncePerFreezeWithLatestPts() {
        val losses = mutableListOf<Long>()
        val out = mutableListOf<VideoPacket>()
        val asm = FrameAssembler(sendNack = { _, _, _ -> }, emit = { out += it }, onLoss = { losses += it })
        fun put(l: List<ByteArray>, t: Long) = l.forEach { asm.onPacket(it, it.size, t) }
        put(shards(1, idr(1000), key = true), 0)
        put(shards(3, p(300, 3)), 10); put(shards(4, p(300, 4)), 20) // 2 는 사라짐
        asm.tick(30); asm.tick(250) // NACK 뒤 못 채움 → 버림
        assertEquals(listOf(4 * 16667L), losses)
        put(shards(6, p(300, 6)), 300); asm.tick(400); asm.tick(1500) // 5 도 사라짐(얼어 있는 동안) — 다시 부르지 않는다
        assertEquals(1, losses.size)
        put(shards(7, idr(800), key = true), 1600) // 키로 풀린 뒤 다시 잃으면 또 한 번
        put(shards(9, p(300, 9)), 1610); asm.tick(1620); asm.tick(1900)
        assertEquals(2, losses.size)
        assertEquals(9 * 16667L, losses[1])
    }

    /** 손실 멈춤이 키로 풀리면 한 번 표시(Stall kind=loss), 거두면 지운다. */
    @Test fun lossFreezeEndedFlag() {
        val r = Rig()
        shards(1, idr(1000), key = true).forEach { r.put(it, 0) }
        assertFalse(r.asm.takeLossFreezeEnded())
        shards(3, p(300, 3)).forEach { r.put(it, 10) }
        r.asm.tick(31); r.asm.tick(250) // 2 를 버림 → 얼음
        assertFalse(r.asm.takeLossFreezeEnded())
        shards(4, idr(800), key = true).forEach { r.put(it, 400) }
        assertTrue(r.asm.takeLossFreezeEnded())
        assertFalse(r.asm.takeLossFreezeEnded())
    }

    @Test fun twoBlockFrameWithLossInEach() {
        val r = Rig()
        val d = idr(RelayProtocol.BLOCK_BYTES + 5000)
        val f = shards(1, d, key = true)
        // 블록마다 데이터 샤드 하나씩 뺀다.
        val dropped = f.filter { val h = RelayProtocol.VideoHeader(it); h.shard == 3 }
        f.filter { it !in dropped }.forEach { r.put(it, 0) }
        assertEquals(1, r.out.size)
        assertArrayEquals(d, (r.out[0] as VideoPacket.Frame).data)
    }

    @Test fun sessionMetaPassesAndDuplicatesIgnored() {
        val r = Rig()
        val meta = ByteBuffer.allocate(32).put(1).put(0x21).putShort(0).putInt(session).putInt(1).put(0).put(1).put(0).put(0).put(0).put(0)
            .putShort(0).putInt(720).putLong(Long.MIN_VALUE or 1536L).array()
        repeat(3) { r.put(meta, 0) }
        assertEquals(1, r.out.size)
        assertEquals(1536, (r.out[0] as VideoPacket.Session).width)
    }

    @Test fun audioFillsSingleLossFromPrev() {
        val out = mutableListOf<VideoPacket>()
        val a = AudioAssembler { out += it }
        fun pkt(seq: Int, cur: Byte, prev: Byte?): RelayProtocol.Audio {
            val d = byteArrayOf(cur); val pv = prev?.let { byteArrayOf(it) } ?: ByteArray(0)
            val b = ByteBuffer.allocate(36 + 1 + pv.size).put(1).put(0x22).putShort(0).putInt(session).putInt(seq).putInt(0x00616163)
                .putLong(seq * 21333L).putShort(1).putShort(pv.size.toShort()).putLong((seq - 1) * 21333L).put(d).put(pv).array()
            return RelayProtocol.Audio(b, b.size)
        }
        a.onPacket(pkt(1, 1, null)); a.onPacket(pkt(3, 3, 2)); a.onPacket(pkt(3, 3, 2)) // 2 빠짐 → 3 의 prev 로, 3 중복
        assertEquals(listOf<Byte>(1, 2, 3), out.map { (it as VideoPacket.Frame).data[0] })
        assertEquals(1, a.recovered)
        assertEquals(0x00616163, a.codec)
    }

    /** 데이터 샤드로 먼저 완성된 뒤 오는 패리티는 손실도 늦음도 아니다. */
    @Test fun parityAfterCompletionIsNotLoss() {
        val r = Rig()
        shards(1, idr(13_000), key = true).forEach { r.put(it, 0) }
        assertEquals("0.00", r.field("udp_loss_pct"))
        assertEquals("0", r.field("late_shard_n"))
    }

    /** 모두가 늦게 오는 지연 급등: 잃었다는 증거가 없으면 NACK 도 버리기도 하지 않고 기다린다. */
    @Test fun delaySpikeWithoutLossSendsNoNack() {
        val r = Rig()
        val f = shards(1, idr(13_000), key = true)
        f.take(5).forEach { r.put(it, 0) } // 앞 다섯 샤드 뒤 300ms 멈춤
        for (t in 10L..300L step 10) r.asm.tick(t)
        assertTrue(r.nacks.isEmpty())
        assertEquals(0, r.out.size)
        f.drop(5).forEach { r.put(it, 310) }
        assertEquals(1, r.out.size)
        assertEquals("0", r.field("frame_drop_incomplete_n"))
    }

    /** 소리 순서 바뀜: 빠졌다고 셌다가 늦게 온 것은 늦음으로 고친다. */
    @Test fun audioReorderCountsLateNotLost() {
        val out = mutableListOf<VideoPacket>()
        val a = AudioAssembler { out += it }
        fun pkt(seq: Int): RelayProtocol.Audio {
            val b = ByteBuffer.allocate(37).put(1).put(0x22).putShort(0).putInt(session).putInt(seq).putInt(0x00616163)
                .putLong(seq * 21333L).putShort(1).putShort(0).putLong(0).put(seq.toByte()).array()
            return RelayProtocol.Audio(b, b.size)
        }
        a.onPacket(pkt(1)); a.onPacket(pkt(4)); a.onPacket(pkt(2)); a.onPacket(pkt(3))
        assertEquals(0, a.lost)
        assertEquals(2, a.late)
    }

    // ── raw PCM 조각(AUDIO_PIECE) ──

    /** 중계기 PieceAudio 와 같은 규칙으로 조각을 만든다: 데이터 ⌈len/1200⌉, 패리티 max(1, ⌈data×0.2⌉). */
    private fun pieces(seq: Int, data: ByteArray, head: Long = seq * 20_000L): List<RelayProtocol.AudioPiece> {
        val nData = (data.size + 1199) / 1200
        val size = (data.size + nData - 1) / nData
        val nParity = maxOf(1, (nData * 2 + 9) / 10)
        val sh = Array(nData + nParity) { i -> ByteArray(size).also { if (i < nData) data.copyInto(it, 0, i * size, minOf(data.size, (i + 1) * size)) } }
        ReedSolomon(nData, nParity).encode(sh)
        return sh.mapIndexed { i, s ->
            val b = ByteBuffer.allocate(32 + size).put(1).put(0x27).putShort(0).putInt(session).putInt(seq).putInt(RelayProtocol.CODEC_RAW)
                .putLong(head).putInt(data.size).put(i.toByte()).put(nData.toByte()).put(nParity.toByte()).put(0).put(s).array()
            RelayProtocol.AudioPiece(b, b.size)
        }
    }

    private fun pcm(seq: Int) = ByteArray(3840) { (it * 7 + seq).toByte() }

    /** 조각 하나를 잃어도 곧바로(뒤 조각을 기다리지 않고) 되살려 tcp 길과 같은 소리 패킷을 낸다. */
    @Test fun rawAudioRecoversOneLostPieceWithoutWaiting() {
        val out = mutableListOf<VideoPacket>()
        val a = AudioAssembler { out += it }
        for (seq in 1..5) {
            val p = pieces(seq, pcm(seq))
            assertEquals(5, p.size) // 3840B → 데이터 4(960B) + 패리티 1
            p.filterIndexed { i, _ -> i != seq % 5 }.forEach { a.onPiece(it) }
            assertEquals(seq, out.size) // 그 프레임의 조각만으로 나왔다
        }
        out.forEachIndexed { i, pk ->
            pk as VideoPacket.Frame
            assertArrayEquals(pcm(i + 1), pk.data)
            assertEquals((i + 1) * 20_000L, pk.ptsUs)
        }
        assertEquals(RelayProtocol.CODEC_RAW, a.codec)
        assertEquals(4, a.recovered) // 데이터 조각을 잃은 4번(seq 4 는 패리티를 잃었다)
        assertEquals(0, a.lost)
    }

    /** 한 프레임에서 둘을 잃으면 그 20ms 는 건너뛴다(뒤 프레임이 완성될 때 잃음으로 센다). 늦게 온 조각은 늦음, 중복은 무시. */
    @Test fun rawAudioTwoLostPiecesSkipsFrame() {
        val out = mutableListOf<VideoPacket>()
        val a = AudioAssembler { out += it }
        pieces(1, pcm(1)).forEach { a.onPiece(it) }
        val p2 = pieces(2, pcm(2))
        p2.drop(2).forEach { a.onPiece(it) } // 0·1 잃음 → 셋뿐
        assertEquals(1, out.size)
        pieces(3, pcm(3)).forEach { a.onPiece(it); a.onPiece(it) }
        assertEquals(2, out.size)
        assertArrayEquals(pcm(3), (out[1] as VideoPacket.Frame).data)
        assertEquals(1, a.lost)
        a.onPiece(p2[0]) // 늦게 온 조각
        assertEquals(0, a.lost); assertEquals(1, a.late)
        assertEquals(2, out.size)
    }

    private fun field(line: String, k: String) = Regex("""(?:^| )$k=(\S+)""").find(line)!!.groupValues[1]

    /**
     * 실기기에서 본 경우: LTE 가 2초 멈춘 동안 블록 0 의 앞 샤드만 온 프레임들을 버렸고, 멈춤이 풀리자 나머지 샤드가
     * 몰려 왔다(late_shard 1496). 늦은 샤드는 늦음으로만 세고 손실률은 0~100 안이어야 한다.
     */
    @Test fun lateShardsAfterSpikeNeverMakeLossNegative() {
        val r = Rig()
        shards(1, idr(800), key = true).forEach { r.put(it, 0) }
        val two = RelayProtocol.BLOCK_BYTES + 5000 // 블록 둘
        val lost = (2L..6L).map { shards(it, p(two, it.toInt())) }
        lost.forEach { f -> f.take(2).forEach { r.put(it, 10) } } // 블록 0 의 앞 두 샤드만
        for (t in 20L..1_100L step 10) r.asm.tick(t) // NACK 해도 안 오고 → 버림
        val w1 = r.asm.window(1_200)
        assertEquals("5", field(w1, "frame_drop_incomplete_n"))
        val loss1 = field(w1, "udp_loss_pct").toDouble()
        assertTrue("w1 loss=$loss1", loss1 in 0.0..100.0 && loss1 > 0.0)
        // 멈춤이 풀려 남은 샤드가 몰려 온다(못 본 블록 1 포함). 그리고 다음 키프레임.
        val late = lost.sumOf { f -> f.drop(2).size }
        lost.forEach { f -> f.drop(2).forEach { r.put(it, 1_300) } }
        shards(7, idr(800), key = true).forEach { r.put(it, 1_300) }
        val w2 = r.asm.window(2_000)
        assertEquals(late.toString(), field(w2, "late_shard_n"))
        assertEquals("0.00", field(w2, "udp_loss_pct")) // 프레임 7 만 셈에 든다
        val total = r.field("udp_loss_pct").toDouble()
        assertTrue("total=$total", total in 0.0..100.0)
    }

    /** 데이터 샤드로 완성된 프레임의 패리티가 다음 창에 오면 그 프레임 몫이다: 앞 창은 손실, 뒤 창은 음수가 되지 않는다. */
    @Test fun parityAcrossWindowBoundaryIsNotLossNorNegative() {
        val r = Rig()
        val f = shards(1, idr(13_000), key = true) // 데이터 11 + 패리티 3
        val nData = RelayProtocol.VideoHeader(f[0]).data
        f.take(nData).forEach { r.put(it, 0) }
        assertEquals(1, r.out.size)
        assertEquals("-", field(r.asm.window(100), "udp_loss_pct")) // 아직 패리티를 기다린다
        f.drop(nData).forEach { r.put(it, 200) }
        assertEquals("0.00", field(r.asm.window(1_000), "udp_loss_pct"))
        assertEquals("0", r.field("late_shard_n"))
    }

    /** 패리티가 끝내 안 오면 그만큼은 손실이다(완성은 됐어도). */
    @Test fun missingParityCountsAsLossAfterSettle() {
        val r = Rig()
        val f = shards(1, idr(13_000), key = true)
        val nData = RelayProtocol.VideoHeader(f[0]).data
        f.take(nData).forEach { r.put(it, 0) }
        val loss = field(r.asm.window(1_000), "udp_loss_pct").toDouble()
        assertEquals(100.0 * (f.size - nData) / f.size, loss, 0.01)
    }

    /**
     * flac·opus UDP: 설정 패킷도 AUDIO·AUDIO_PIECE 와 seq 하나를 같이 쓴다. 스트림 중간에 설정이 다시 오면(공유 서버 재시작 등)
     * 그 seq 를 빠짐으로 세지 않고, 설정 다음 AUDIO 가 싣고 온 prev(설정 앞 프레임, 이미 냈다)를 다시 내지 않는다.
     */
    @Test fun midStreamConfigSeqIsNotLossNorDuplicate() {
        val out = mutableListOf<VideoPacket>()
        val a = AudioAssembler { out += it }
        fun pkt(seq: Int, cur: Byte, prev: Byte?, config: Boolean = false): RelayProtocol.Audio {
            val d = byteArrayOf(cur); val pv = prev?.let { byteArrayOf(it) } ?: ByteArray(0)
            val b = ByteBuffer.allocate(36 + 1 + pv.size).put(1).put(0x22).putShort(if (config) RelayProtocol.FLAG_CONFIG.toShort() else 0)
                .putInt(session).putInt(seq).putInt(0x6f707573)
                .putLong(seq * 20_000L or (if (config) 1L shl 62 else 0L)).putShort(1).putShort(pv.size.toShort()).putLong((seq - 1) * 20_000L).put(d).put(pv).array()
            return RelayProtocol.Audio(b, b.size)
        }
        a.onPacket(pkt(1, 100, null, config = true))
        a.onPacket(pkt(2, 2, null)); a.onPacket(pkt(3, 3, 2))
        a.onPacket(pkt(4, 101, null, config = true)) // 중간 설정
        a.onPacket(pkt(5, 5, 3)) // 설정 앞 프레임(3)을 prev 로 실어 와도 된다
        a.onPacket(pkt(4, 101, null, config = true)) // 설정 다시 보냄(50·200ms)
        a.onPacket(pkt(6, 6, 5))
        val data = out.filterIsInstance<VideoPacket.Frame>().filter { !it.config }.map { it.data[0] }
        assertEquals(listOf<Byte>(2, 3, 5, 6), data)
        assertEquals(0, a.lost)
        assertEquals(0, a.recovered)
    }

    /** 설정 앞에서 데이터를 잃었으면 그만큼은 잃음이다(설정 seq 는 빼고). */
    @Test fun lossBeforeMidStreamConfigIsCounted() {
        val a = AudioAssembler { }
        fun pkt(seq: Int, config: Boolean = false): RelayProtocol.Audio {
            val b = ByteBuffer.allocate(37).put(1).put(0x22).putShort(if (config) RelayProtocol.FLAG_CONFIG.toShort() else 0)
                .putInt(session).putInt(seq).putInt(0x6f707573)
                .putLong(seq * 20_000L).putShort(1).putShort(0).putLong(0).put(seq.toByte()).array()
            return RelayProtocol.Audio(b, b.size)
        }
        a.onPacket(pkt(1, config = true)); a.onPacket(pkt(2)); a.onPacket(pkt(5, config = true)); a.onPacket(pkt(6))
        assertEquals(2, a.lost) // 3·4
    }

    /** 다시 보낸 것도 잃으면 60ms 뒤 한 번 더 NACK 하고, 그것으로 채운다(손실 5% 에서 1.5초 얼던 것). */
    @Test fun secondNackRecoversWhenResendIsLost() {
        val r = Rig()
        val f1 = shards(1, idr(2390), key = true) // 데이터 2·패리티 1
        r.put(f1[2], 0) // 패리티만 → 증거(번호 건너뜀)
        r.asm.tick(11)
        assertEquals(1, r.nacks.size)
        r.asm.tick(50); assertEquals(1, r.nacks.size) // 아직 60ms 전
        r.asm.tick(72); assertEquals(2, r.nacks.size) // 두 번째
        r.asm.tick(140); assertEquals(2, r.nacks.size) // 블록마다 2번까지
        r.put(f1[0].also { it[3] = (it[3].toInt() or 4).toByte() }, 150)
        assertEquals(1, r.out.size)
        assertEquals("0", r.field("frame_drop_incomplete_n"))
    }
}
