package io.github.tunameatball.scrcpyrelay

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoDecoderPhasesTest {
    /** Decoder created 끝 칸: 목록·만들기·configure·start ms. 자원 회수 대기는 start_ms 로 드러난다. */
    @Test fun phaseFields() = assertEquals(
        "list_ms=40 new_ms=30 configure_ms=35 start_ms=608",
        VideoDecoder.phaseFields(1_000, 1_040, 1_070, 1_105, 1_713),
    )
}
