package io.github.tunameatball.scrcpyrelay.audio

import org.junit.Assert.assertEquals
import org.junit.Test

/** 소리 기본값 Opus(0.6.4). 0.6.4 의 한 번만 하는 이행은 1.0.8 에서 뺐다(모든 기기가 지났다). */
class AudioCodecDefaultTest {
    @Test fun defaultIsOpusForMissingOrUnknown() {
        assertEquals("opus", AudioCodecDefault.normalize(null))
        assertEquals("opus", AudioCodecDefault.normalize("aac")) // 0.5.x
        assertEquals("opus", AudioCodecDefault.normalize(""))
    }

    @Test fun userChoiceIsKept() {
        assertEquals("raw", AudioCodecDefault.normalize("raw"))
        assertEquals("flac", AudioCodecDefault.normalize("flac"))
        assertEquals("opus", AudioCodecDefault.normalize("opus"))
    }
}
