package io.github.tunameatball.scrcpyrelay.audio

import org.junit.Assert.assertEquals
import org.junit.Test

/** 소리 기본값 Opus. 저장값이 없거나 모르면 Opus. */
class AudioCodecDefaultTest {
    @Test fun defaultIsOpusForMissingOrUnknown() {
        assertEquals("opus", AudioCodecDefault.normalize(null))
        assertEquals("opus", AudioCodecDefault.normalize("aac")) // 모르는 값
        assertEquals("opus", AudioCodecDefault.normalize(""))
    }

    @Test fun userChoiceIsKept() {
        assertEquals("raw", AudioCodecDefault.normalize("raw"))
        assertEquals("flac", AudioCodecDefault.normalize("flac"))
        assertEquals("opus", AudioCodecDefault.normalize("opus"))
    }
}
