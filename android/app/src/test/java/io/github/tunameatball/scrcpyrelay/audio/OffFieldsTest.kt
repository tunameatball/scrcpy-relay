package io.github.tunameatball.scrcpyrelay.audio

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** 끔 세션의 Stats·summary 는 켬과 같은 칸을 `-` 로 채운다(끔 줄에 aud_target_ms 등이 빠져 있었다). */
class OffFieldsTest {
    private val src = File("src/main/java/io/github/tunameatball/scrcpyrelay/audio/AudioPlayer.kt").readText()
    private fun fieldsIn(from: String, to: String) =
        Regex("""(\w+)=\$""").findAll(src.substring(src.indexOf(from), src.indexOf(to))).map { it.groupValues[1] }.toList()

    @Test fun statsFieldsMatch() {
        assertEquals(listOf("audio") + AudioPlayer.STATS_FIELDS, fieldsIn("fun windowStats", "fun summary"))
        assertEquals("audio=off " + AudioPlayer.STATS_FIELDS.joinToString(" ") { "$it=-" }, AudioPlayer.OFF_STATS)
    }

    @Test fun summaryFieldsMatch() {
        assertEquals(listOf("audio") + AudioPlayer.SUMMARY_FIELDS, fieldsIn("fun summary", "companion object"))
        assertEquals("audio=off aud_drop_ms=- aud_underrun_n=- av_diff_p95_ms=- av_base_ms=- av_fix_n=- aud_target_ms=- " +
            "aud_target_changes=- aud_track_ms=- aud_drift_ms=- aud_insert_ms=- aud_bytes=- aud_buf_p50_ms=- aud_play_lat_p50_ms=- " +
            "aud_play_lat_p95_ms=- aud_codec=-", AudioPlayer.OFF_SUMMARY)
    }
}
