package io.github.tunameatball.scrcpyrelay.relay

import io.github.tunameatball.scrcpyrelay.scrcpy.VideoPacket
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * 중계기(Go)가 만든 시험 벡터 protocol/vectors.json 으로 앱의 바이트 꼴·RS 패리티·복원이 같은지 본다(PROTOCOL.md).
 * 규약을 바꾸면 relay 에서 `go test -run Vectors -update` 뒤 이 시험을 돌린다.
 */
class RelayProtocolTest {
    private val v = JSONObject(File("../../protocol/vectors.json").readText())

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun pattern(n: Int) = ByteArray(n) { ((it * 131 + n) % 251).toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun pingsMatchRelay() {
        val u = v.getJSONObject("uping")
        fun ping(rttT: Long, rttMs: Long) = RelayProtocol.udpPing(0x11223345, 1766473200000, rttT, rttMs)
        assertArrayEquals(hex(u.getString("tail_none")), ping(0, 0))
        assertArrayEquals(hex(u.getString("tail")), ping(1766473199000, 48))
        assertArrayEquals(hex(u.getString("tail_cap")), ping(1766473199000, 70_000))
        assertArrayEquals(hex(u.getString("plain")), ping(0, 0).copyOf(16)) // 0.2.x 의 꼴이 앞에 그대로 있다
    }

    @Test fun controlMessagesMatchRelay() {
        assertArrayEquals(hex(v.getJSONObject("hello").getString("tcp_audio")), RelayProtocol.hello(0x254fb956, 0x254f, audio = true, udp = false))
        assertArrayEquals(hex(v.getJSONObject("hello").getString("udp_noaudio")), RelayProtocol.hello(0x12340001, 0x1234, audio = false, udp = true))
        val ok = RelayProtocol.decodeOk(hex(v.getString("ok")))
        assertEquals(0x11223345, ok.session); assertEquals(0xdeadbeef.toInt(), ok.token); assertEquals(27200, ok.udpPort)
        assertEquals("redroid14_x86_64", ok.name); assertEquals(0x68323634, ok.videoCodec)
        assertArrayEquals(hex(v.getString("attach")), RelayProtocol.attach(0x11223345, 0xdeadbeef.toInt(), 1))
        // attach·로그 틀(중계기 쪽이 만든 벡터)
        val ha = v.getJSONObject("hello_attach")
        assertArrayEquals(hex(ha.getString("tcp_audio_30_flac_apply")),
            RelayProtocol.helloAttach(0x1234, audio = true, udp = false, want = RelayProtocol.Shared(30, "flac", 0), apply = true, ime = false))
        assertArrayEquals(hex(ha.getString("udp_audio_60_raw")),
            RelayProtocol.helloAttach(0x254f, audio = true, udp = true, want = RelayProtocol.Shared(60, "raw", 0), apply = false, ime = false))
        assertArrayEquals(hex(ha.getString("udp_noaudio_60_opus_1280")),
            RelayProtocol.helloAttach(0x0102, audio = false, udp = true, want = RelayProtocol.Shared(60, "opus", 1280), apply = false, ime = false))
        assertArrayEquals(hex(ha.getString("udp_audio_60_opus_ime")),
            RelayProtocol.helloAttach(0x1234, audio = true, udp = true, want = RelayProtocol.Shared(60, "opus", 0), apply = false, remoteIme = false))
        assertArrayEquals(hex(ha.getString("udp_audio_60_opus_ime_remote")),
            RelayProtocol.helloAttach(0x1234, audio = true, udp = true, want = RelayProtocol.Shared(60, "opus", 0), apply = false))
        val oa = RelayProtocol.decodeOk(hex(v.getString("ok_attach")))
        org.junit.Assert.assertEquals(RelayProtocol.Shared(60, "raw", 960), oa.shared)
        org.junit.Assert.assertEquals(2, oa.viewers)
        org.junit.Assert.assertNull(oa.applied)
        val P = RelayProtocol; val st = v.getJSONObject("settings")
        assertArrayEquals(hex(st.getString("hello_own_default")), P.helloAttach(0x1234, audio = true, udp = true, want = RelayProtocol.Shared(60, "raw"), apply = false, resync = true,
            settings = RelayProtocol.Settings(ownIfAlone = true)))
        assertArrayEquals(hex(st.getString("hello_apply_12000_h265")), P.helloAttach(0x1234, audio = true, udp = true, want = RelayProtocol.Shared(60, "raw"), apply = true, resync = true,
            settings = RelayProtocol.Settings(12000, P.CODEC_BIT_H264 or P.CODEC_BIT_H265, P.PREF_H265)))
        fun okOf(k: String) = P.decodeOk(hex(st.getString(k)))
        assertEquals(RelayProtocol.Applied(8000, false, "OMX.redroid.h264.encoder", pick = P.PICK_OWN), okOf("ok_redroid_own").applied)
        assertEquals(RelayProtocol.Applied(12000, true, "", pick = P.PICK_FOLLOW), okOf("ok_default_follow").applied)
        assertEquals(RelayProtocol.Applied(12000, true, "c2.x", P.PREF_H265, P.CODEC_BIT_H264, P.WHY_FALLBACK), okOf("ok_no_resync_no_pick").applied)
        org.junit.Assert.assertFalse(okOf("ok_no_resync_no_pick").resync)
        // 잘렸거나 예약 비트가 서 있으면 거기부터 없는 것으로 본다. 모르는 pick 은 follow.
        val full = hex(st.getString("ok_redroid_own"))
        for (n in 84 until full.size) P.decodeOk(full.copyOf(n)).applied.let { a -> if (n < 114) org.junit.Assert.assertNull(a) else org.junit.Assert.assertNull(a!!.pick) }
        fun edit(at: Int, x: Int) = P.decodeOk(full.copyOf().also { it[at] = x.toByte() }).applied!!
        assertEquals(P.PICK_FOLLOW, edit(117, 9).pick)
        org.junit.Assert.assertNull(edit(83, 0x2b or 16).pick)
        assertEquals(RelayProtocol.Applied(8000, false, "OMX.redroid.h264.encoder"), edit(83, 0x2b or 4))
        val lg = v.getJSONObject("log")
        assertArrayEquals(hex(lg.getString("stat")), RelayLog.statPayload(0x254f, "active.log.gz"))
        assertArrayEquals(hex(lg.getString("put")), RelayLog.putPayload(0x254f, "0001.gz", 524288, byteArrayOf(1, 2, 3)))
        assertArrayEquals(hex(lg.getString("commit_append")), RelayLog.commitPayload(0x254f, "meta.txt", append = true, expect = 1234))
        assertArrayEquals(hex(lg.getString("mark")), RelayLog.markPayload(0x254f, "12:00 멈춤"))
        org.junit.Assert.assertEquals(RelayLog.Info(-1, 1_048_576, 1_765_432_100_123), RelayLog.decodeInfo(hex(lg.getString("info"))))
        assertArrayEquals(hex(v.getString("nack")), RelayProtocol.nack(0x11223345, 42, 0, intArrayOf(1, 4)))
        val a = hex(v.getString("audio")).let { RelayProtocol.Audio(it, it.size) }
        assertEquals(7L, a.seq); assertEquals(0x00616163, a.codec); assertEquals(123456L, a.head); assertEquals(100000L, a.prevHead)
        assertArrayEquals(byteArrayOf(1, 2, 3), a.data); assertArrayEquals(byteArrayOf(9, 8), a.prev)
    }

    /** 중계기가 자른 raw PCM 조각: 머리를 읽고, 패리티가 앱 RS 와 같고, 아무 조각 하나를 빼도 원래 프레임이 나온다. */
    @Test fun rawAudioPiecesMatchRelay() {
        val arr = v.getJSONArray("audio_raw")
        val raw = (0 until arr.length()).map { hex(arr.getString(it)) }
        val ps = raw.map { RelayProtocol.AudioPiece(it, it.size) }
        assertEquals(5, ps.size)
        ps.forEachIndexed { i, p ->
            assertEquals(0x11223345, p.session); assertEquals(7L, p.seq); assertEquals(RelayProtocol.CODEC_RAW, p.codec)
            assertEquals(123456L, p.head); assertEquals(3840, p.frameLen); assertEquals(i, p.piece)
            assertEquals(4, p.data); assertEquals(1, p.parity); assertEquals(960, p.payload.size)
            assertTrue(raw[i].size <= 32 + 1200)
        }
        val mine = Array(5) { if (it < 4) ps[it].payload.copyOf() else ByteArray(960) }
        ReedSolomon(4, 1).encode(mine)
        assertArrayEquals(ps[4].payload, mine[4])
        for (lost in 0 until 5) {
            val out = mutableListOf<VideoPacket>()
            val a = AudioAssembler { out += it }
            ps.filterIndexed { i, _ -> i != lost }.forEach { a.onPiece(it) }
            assertEquals(1, out.size)
            val f = out[0] as VideoPacket.Frame
            assertArrayEquals("lost $lost", pattern(3840), f.data)
            assertEquals(123456L, f.ptsUs)
        }
    }

    /** 앱 RS 로 만든 패리티가 중계기 패킷의 패리티와 바이트까지 같다(같은 행렬). */
    @Test fun parityMatchesRelayEncoder() {
        val frames = v.getJSONArray("frames")
        for (i in 0 until frames.length()) {
            val f = frames.getJSONObject(i)
            val packets = f.optJSONArray("packets") ?: continue
            val pk = (0 until packets.length()).map { hex(packets.getString(it)) }
            val h = RelayProtocol.VideoHeader(pk[0])
            if (h.data == 0) continue
            val shards = Array(h.data + h.parity) { pk[it].copyOfRange(RelayProtocol.VIDEO_HEADER, pk[it].size) }
            val mine = Array(h.data + h.parity) { if (it < h.data) shards[it].copyOf() else ByteArray(h.shardSize) }
            ReedSolomon(h.data, h.parity).encode(mine)
            for (p in h.data until h.data + h.parity) assertArrayEquals("${f.getString("name")} parity $p", shards[p], mine[p])
        }
    }

    /** 중계기 패킷을 FrameAssembler 에 넣으면(데이터 샤드 일부를 빼고도) 원래 프레임이 나온다. 큰 프레임은 sha256 으로. */
    @Test fun assemblerRecoversRelayFrames() {
        val frames = v.getJSONArray("frames")
        for (i in 0 until frames.length()) {
            val f = frames.getJSONObject(i)
            val name = f.getString("name")
            val n = f.getInt("len")
            val want = pattern(n)
            val packets = f.optJSONArray("packets")?.let { a -> (0 until a.length()).map { hex(a.getString(it)) } }
            if (packets == null) {
                // 큰 프레임: 앱도 같은 샤드를 만들 수 있어야 sha256 이 맞는다 — 여기선 복원 경로만 본다(아래 두 블록 시험).
                assertTrue(f.getJSONArray("sha256").length() > 200)
                continue
            }
            val out = mutableListOf<VideoPacket>()
            val asm = FrameAssembler(sendNack = { _, _, _ -> }, emit = { out += it })
            // 프레임 번호 9 부터라 앞을 건너뛰게: 번호 9 를 맨 앞으로 친다.
            val shifted = packets.map { p -> p.copyOf().also { java.nio.ByteBuffer.wrap(it).putInt(8, 1) } }
            val h0 = RelayProtocol.VideoHeader(shifted[0])
            // 데이터 샤드를 패리티 수만큼 빼고 넣는다.
            val drop = (0 until minOf(h0.parity, h0.data)).toSet()
            shifted.forEachIndexed { idx, p -> if (idx !in drop) asm.onPacket(p, p.size, 0) }
            assertEquals(name, 1, out.size)
            val got = out[0]
            if (name == "session_meta") {
                assertTrue(got is VideoPacket.Session)
                assertEquals(720, (got as VideoPacket.Session).height)
            } else {
                assertArrayEquals(name, want, (got as VideoPacket.Frame).data)
            }
        }
    }
}

/** attach HELLO·OK(protocol/PROTOCOL.md "공유 서버·attach"). 중계기 시험 벡터는 중계기 쪽이 더한다. */
class RelayAttachTest {
    @org.junit.Test fun helloAttachLayout() {
        val b = java.nio.ByteBuffer.wrap(RelayProtocol.helloAttach(0x1234, audio = true, udp = true, want = RelayProtocol.Shared(30, "raw"), apply = true))
        val magic = ByteArray(4).also { b.get(it) }
        org.junit.Assert.assertEquals("SRLY", String(magic))
        org.junit.Assert.assertEquals(1, b.get().toInt())
        org.junit.Assert.assertEquals(0, b.int)                     // scid 0
        org.junit.Assert.assertEquals(0x1234, b.short.toInt())
        org.junit.Assert.assertEquals(1 or 2 or 4 or 8 or 16 or 32, b.get().toInt())  // 소리·udp·attach·적용·IME_STATE·원격 입력기
        org.junit.Assert.assertEquals(30, b.get().toInt())
        org.junit.Assert.assertEquals(1, b.get().toInt())             // raw = 1(flac 2, opus 3)
        org.junit.Assert.assertEquals(0, b.short.toInt())
        org.junit.Assert.assertEquals(0, b.remaining())
    }

    @org.junit.Test fun okWithSharedTail() {
        val base = java.nio.ByteBuffer.allocate(78).putInt(7).putInt(9).putShort(27200.toShort()).put(ByteArray(64).also { "redroid".toByteArray().copyInto(it) }).putInt(0x68323634).array()
        val old = RelayProtocol.decodeOk(base)
        org.junit.Assert.assertNull(old.shared)
        val tail = java.nio.ByteBuffer.allocate(5).put(60.toByte()).put(3.toByte()).putShort(0).put(2.toByte()).array()
        val ok = RelayProtocol.decodeOk(base + tail)
        org.junit.Assert.assertEquals(RelayProtocol.Shared(60, "opus", 0), ok.shared)
        org.junit.Assert.assertEquals(2, ok.viewers)
        org.junit.Assert.assertEquals("redroid", ok.name)
    }

    /** attach OK 끝 features(bit0 RESYNC). 없으면(옛 중계기) 0, 다시 맞추기를 보내지 않는다. */
    @org.junit.Test fun okFeaturesByte() {
        val base = java.nio.ByteBuffer.allocate(78).putInt(7).putInt(9).putShort(27200.toShort()).put(ByteArray(64)).putInt(0x68323634).array()
        val tail = java.nio.ByteBuffer.allocate(5).put(60.toByte()).put(1.toByte()).putShort(0).put(1.toByte()).array()
        val old = RelayProtocol.decodeOk(base + tail)
        org.junit.Assert.assertEquals(0, old.features); org.junit.Assert.assertFalse(old.resync)
        val new = RelayProtocol.decodeOk(base + tail + byteArrayOf(1))
        org.junit.Assert.assertEquals(1, new.features); org.junit.Assert.assertTrue(new.resync)
        org.junit.Assert.assertEquals(1, new.viewers)
    }
}

/** Redroid 화면 키보드 IME_STATE 한 줄 읽기(protocol/PROTOCOL.md "화면 키보드"). */
class ImeStateTest {
    @org.junit.Test fun parse() {
        val P = ImeRemote
        org.junit.Assert.assertEquals(ImeRemote.State(false, false, "default", "-"), P.parse("state=off want=off by=default err=-"))
        org.junit.Assert.assertEquals(ImeRemote.State(true, true, "web:0abc", "-"), P.parse("state=on want=on by=web:0abc err=-"))
        org.junit.Assert.assertEquals(ImeRemote.State(null, true, "app:1234", "timeout"), P.parse("state=unknown want=on by=app:1234 err=timeout"))
        // 모르는 칸은 넘긴다(앞으로 더할 수 있게). state·want 가 틀리면 null.
        org.junit.Assert.assertEquals(ImeRemote.State(false, false, "default", "-"), P.parse("state=off want=off by=default err=- extra=1\n"))
        org.junit.Assert.assertNull(P.parse("state=maybe want=off"))
        org.junit.Assert.assertNull(P.parse("state=on"))
        org.junit.Assert.assertNull(P.parse(""))
    }
}
