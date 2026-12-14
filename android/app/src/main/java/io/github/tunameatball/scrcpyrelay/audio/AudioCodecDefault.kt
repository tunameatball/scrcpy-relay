package io.github.tunameatball.scrcpyrelay.audio

/**
 * 이 기기가 받을 소리 코덱의 기본값(0.6.4: Opus).
 * 근거(테스트 폰 BT 0.6.3): Wi-Fi Opus 끊김 0·av_diff p95 88ms(raw 73), LTE 데이터가 1분 약 11MB → 약 1MB, 중계기 CPU 약 6%.
 * 안드로이드 API 없이 시험한다(AudioCodecDefaultTest).
 */
object AudioCodecDefault {
    const val DEFAULT = "opus"

    /** 저장된 값 → 쓸 코덱. 없거나 모르는 값(0.5.x 의 aac 포함)은 기본. */
    fun normalize(stored: String?): String = stored.takeIf { it == "raw" || it == "flac" || it == "opus" } ?: DEFAULT
}
