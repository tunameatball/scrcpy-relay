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
        check("scrcpy_codec", mapOf("H264" to ScrcpySession.CODEC_H264, "AAC" to AudioHeader.CODEC_AAC, "RAW" to AudioHeader.CODEC_RAW,
            "FLAC" to AudioHeader.CODEC_FLAC, "OPUS" to AudioHeader.CODEC_OPUS).mapValues { it.value.toLong() })
        assertEquals(AudioHeader.CODEC_RAW, P.CODEC_RAW)
        check("sizes", mapOf("MAX_FRAME" to P.MAX_FRAME, "VIDEO_HEADER" to P.VIDEO_HEADER, "AUDIO_HEADER" to P.AUDIO_HEADER,
            "AUDIO_PIECE_HEADER" to P.AUDIO_PIECE_HEADER,
            "HELLO_LEGACY" to P.hello(1, 1, audio = true, udp = false).size,
            "HELLO_ATTACH" to P.helloAttach(1, audio = true, udp = false, want = RelayProtocol.Shared(60, "raw"), apply = false).size).mapValues { it.value.toLong() })
        assertEquals(c.getJSONObject("sizes").getLong("MAX_SHARD") * c.getJSONObject("sizes").getLong("MAX_DATA_SHARDS"), P.BLOCK_BYTES.toLong())
        check("shared", mapOf("SHARED_PREFIX" to ScrcpyServer.SHARED_PREFIX.toLong()))
        check("log", mapOf("MAX_PUT" to RelayLog.MAX_PUT.toLong(), "MAX_MARK" to RelayLog.MAX_MARK.toLong()))
    }
}
