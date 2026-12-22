package io.github.tunameatball.scrcpyrelay.audio

/**
 * 이 기기가 받을 소리 코덱의 기본값(Opus).
 * 까닭: raw(48kHz 스테레오 16비트)는 1분에 약 11MB 인데 Opus 는 약 1MB 라 셀룰러에서 덜 끊기고, 더해지는 지연은 십몇 ms 다.
 * 안드로이드 API 없이 시험한다(AudioCodecDefaultTest).
 */
object AudioCodecDefault {
    const val DEFAULT = "opus"

    /** 저장된 값 → 쓸 코덱. 없거나 모르는 값은 기본. */
    fun normalize(stored: String?): String = stored.takeIf { it == "raw" || it == "flac" || it == "opus" } ?: DEFAULT
}
