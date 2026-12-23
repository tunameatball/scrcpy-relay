package io.github.tunameatball.scrcpyrelay

import android.media.MediaCodecList
import io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec

/**
 * 이 기기가 받겠다고 알리는 영상 코덱(HELLO codecs). H.264 는 늘, H.265 는 하드웨어 디코더가 있고 이 앱이 떠 있는 동안 실패한 적이 없을 때.
 * 디버그 빌드는 앱 전용 바깥 폴더에 `debug_h265_sw` 파일이 있으면 소프트웨어 디코더도 센다(에뮬레이터 시험).
 */
object VideoCaps {
    /** H.265 를 풀다 실패했다. 앱이 다시 뜰 때까지 H.264 만 받는다. */
    @Volatile var h265Failed = false
    @Volatile private var hw265: List<String>? = null

    fun bits(c: android.content.Context): Int {
        val names = hw265 ?: h265Decoders(allowSoftware(c)).also {
            hw265 = it
            io.github.tunameatball.scrcpyrelay.log.AppLog.i("Video", "h265 decoders=${it.joinToString("|").ifEmpty { "-" }}")
        }
        return VideoCodec.H264.bit or if (names.isNotEmpty() && !h265Failed) VideoCodec.H265.bit else 0
    }

    private fun h265Decoders(allowSoftware: Boolean): List<String> = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && VideoCodec.H265.mime in it.supportedTypes && (allowSoftware || it.isHardwareAccelerated) }.map { it.name }
    }.getOrDefault(emptyList())

    private fun allowSoftware(c: android.content.Context): Boolean =
        c.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 && java.io.File(c.getExternalFilesDir(null), "debug_h265_sw").exists()
}
