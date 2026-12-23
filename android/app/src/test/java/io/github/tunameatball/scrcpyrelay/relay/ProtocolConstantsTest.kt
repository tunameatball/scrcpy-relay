package io.github.tunameatball.scrcpyrelay.relay

import io.github.tunameatball.scrcpyrelay.audio.AudioHeader
import io.github.tunameatball.scrcpyrelay.scrcpy.ScrcpyServer
import io.github.tunameatball.scrcpyrelay.scrcpy.ScrcpySession
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** protocol/constants.json(규약 상수의 원본)과 앱 상수가 같은지 본다. 중계기(constants_test.go)·웹(web/test/protocol.test.ts)도 같은 파일을 본다. */
class ProtocolConstantsTest {
    private val c = JSONObject(File("../../protocol/constants.json").readText())

    private fun check(sec: String, want: Map<String, Long>) {
        val o = c.getJSONObject(sec)
        for ((k, v) in want) assertEquals("$sec.$k", o.getLong(k), v)
    }

    /** 다시 맞추기(새 묶음 resync — 다른 묶음과 따로). */
    @Test fun resyncConstantsMatchProtocol() {
        val r = c.getJSONObject("resync")
        assertEquals(r.getInt("T_RESYNC"), RelayProtocol.T_RESYNC)
        assertEquals(r.getInt("HELLO_FLAG"), RelayProtocol.FLAG_RESYNC)
        assertEquals(r.getInt("OK_FEATURE"), RelayProtocol.OK_FEATURE_RESYNC)
        assertEquals(r.getInt("WHY_OTHER"), RelayProtocol.RESYNC_OTHER)
        assertEquals(r.getInt("WHY_UDP_LOSS"), RelayProtocol.RESYNC_UDP_LOSS)
        assertEquals(r.getInt("WHY_DECODER"), RelayProtocol.RESYNC_DECODER)
        assertEquals(r.getInt("WHY_REATTACH"), RelayProtocol.RESYNC_REATTACH)
        assertEquals(r.getLong("CATCHUP_TIMEOUT_MS"), 5_000L)
        // 연결은 attach HELLO 에 bit6 을 세운다(기본값은 끔 — 공용 vectors.json 의 HELLO 바이트는 그대로).
        assertEquals(RelayProtocol.FLAG_RESYNC, RelayProtocol.helloAttach(1, audio = true, udp = true, want = RelayProtocol.Shared(60, "raw"), apply = false, resync = true)[11].toInt() and RelayProtocol.FLAG_RESYNC)
        assertEquals(0, RelayProtocol.helloAttach(1, audio = true, udp = true, want = RelayProtocol.Shared(60, "raw"), apply = false)[11].toInt() and RelayProtocol.FLAG_RESYNC)
    }

    @Test fun appConstantsMatchProtocol() {
        assertEquals(c.getInt("version"), RelayProtocol.VERSION)
        assertEquals(c.getInt("port"), RelayProtocol.PORT)
        val P = RelayProtocol
        check("tcp", mapOf("HELLO" to P.T_HELLO, "OK" to P.T_OK, "ERR" to P.T_ERR, "ATTACH" to P.T_ATTACH, "HEALTH" to P.T_HEALTH,
            "HEALTH_OK" to P.T_HEALTH_OK, "CTRL" to P.T_CTRL, "PING" to P.T_PING, "PONG" to P.T_PONG, "STATS" to P.T_STATS,
            "LOG_STAT" to RelayLog.T_LOG_STAT, "LOG_INFO" to RelayLog.T_LOG_INFO, "LOG_PUT" to RelayLog.T_LOG_PUT,
            "LOG_COMMIT" to RelayLog.T_LOG_COMMIT, "LOG_MARK" to RelayLog.T_LOG_MARK,
            "IME_SET" to P.T_IME_SET, "IME_STATE" to P.T_IME_STATE, "IME_EDIT" to P.T_IME_EDIT, "IME_INFO" to P.T_IME_INFO).mapValues { it.value.toLong() })
        check("udp", mapOf("U_HELLO" to P.U_HELLO, "U_VIDEO" to P.U_VIDEO, "U_AUDIO" to P.U_AUDIO, "U_NACK" to P.U_NACK, "U_PING" to P.U_PING,
            "U_PONG" to P.U_PONG, "U_HELLO_ACK" to P.U_HELLO_ACK, "U_AUDIO_PIECE" to P.U_AUDIO_PIECE).mapValues { it.value.toLong() })
        check("udp_flags", mapOf("KEY" to P.FLAG_KEY, "CONFIG" to P.FLAG_CONFIG, "RESENT" to P.FLAG_RESENT).mapValues { it.value.toLong() })
        check("hello_flags", mapOf("AUDIO" to P.FLAG_AUDIO, "UDP" to P.FLAG_UDP, "ATTACH" to P.FLAG_ATTACH, "APPLY" to P.FLAG_APPLY, "IME" to P.FLAG_IME, "REMOTE_IME" to P.FLAG_REMOTE_IME).mapValues { it.value.toLong() })
        check("audio_codec_byte", mapOf("RAW" to P.audioCodecByte("raw"), "FLAC" to P.audioCodecByte("flac"), "OPUS" to P.audioCodecByte("opus")).mapValues { it.value.toLong() })
        check("scrcpy_codec", mapOf("H264" to ScrcpySession.CODEC_H264, "H265" to 0x68323635, "AAC" to AudioHeader.CODEC_AAC, "RAW" to AudioHeader.CODEC_RAW,
            "FLAC" to AudioHeader.CODEC_FLAC, "OPUS" to AudioHeader.CODEC_OPUS).mapValues { it.value.toLong() })
        assertEquals(AudioHeader.CODEC_RAW, P.CODEC_RAW)
        check("sizes", mapOf("MAX_FRAME" to P.MAX_FRAME, "VIDEO_HEADER" to P.VIDEO_HEADER, "AUDIO_HEADER" to P.AUDIO_HEADER,
            "AUDIO_PIECE_HEADER" to P.AUDIO_PIECE_HEADER,
            "HELLO_LEGACY" to P.hello(1, 1, audio = true, udp = false).size,
            "HELLO_ATTACH" to P.helloAttach(1, audio = true, udp = false, want = RelayProtocol.Shared(60, "raw"), apply = false).size).mapValues { it.value.toLong() })
        assertEquals(c.getJSONObject("sizes").getLong("MAX_SHARD") * c.getJSONObject("sizes").getLong("MAX_DATA_SHARDS"), P.BLOCK_BYTES.toLong())
        check("settings", mapOf("HELLO_FLAG" to P.FLAG_SETTINGS, "CAP_OWN_IF_ALONE" to P.CAP_OWN_IF_ALONE,
            "HELLO_ATTACH_SETTINGS" to P.helloAttach(1, audio = true, udp = false, want = RelayProtocol.Shared(60, "raw"), apply = false, settings = RelayProtocol.Settings()).size,
            "OK_BITRATE" to P.OK_FEATURE_BITRATE, "OK_CODEC" to P.OK_FEATURE_CODEC, "OK_PICK" to P.OK_FEATURE_PICK,
            "CODEC_H264" to P.CODEC_BIT_H264, "CODEC_H265" to P.CODEC_BIT_H265, "PREF_AUTO" to P.PREF_AUTO, "PREF_H264" to P.PREF_H264, "PREF_H265" to P.PREF_H265,
            "WHY_AUTO" to P.WHY_AUTO, "WHY_USER" to P.WHY_USER, "WHY_FALLBACK" to P.WHY_FALLBACK, "PICK_OWN" to P.PICK_OWN, "PICK_FOLLOW" to P.PICK_FOLLOW,
            "PICK_RECENT_CHANGE" to P.PICK_RECENT_CHANGE, "PICK_APPLY" to P.PICK_APPLY).mapValues { it.value.toLong() })
        check("shared", mapOf("SHARED_PREFIX" to ScrcpyServer.SHARED_PREFIX.toLong()))
        check("log", mapOf("MAX_PUT" to RelayLog.MAX_PUT.toLong(), "MAX_MARK" to RelayLog.MAX_MARK.toLong()))
    }
}
