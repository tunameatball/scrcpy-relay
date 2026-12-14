package io.github.tunameatball.scrcpyrelay.scrcpy

/**
 * scrcpy 서버(v5.0.1) 관련 값. 0.6.0 부터 서버는 중계기가 띄우고 끝낸다(protocol/PROTOCOL.md "공유 서버·attach").
 * 앱은 adb 를 쓰지 않고, 여기엔 기기 접두·로그용 16진 글과 소리 압축 이름만 남는다. 안드로이드 API 를 쓰지 않아 JVM 시험에서도 돈다.
 */
object ScrcpyServer {
    const val VERSION = "5.0.1"

    /** 소리 압축(0.5.1): aac 기본, raw 는 무압축(중계기 HELLO attach 의 audioCodec 0·1). */
    const val AUDIO_CODEC_AAC = "aac"
    const val AUDIO_CODEC_RAW = "raw"

    private const val PREFIX_MASK = 0x7fff
    /** 중계기 공유 서버가 쓰는 접두(scid 0x7fffXXXX). 기기 접두는 이 값을 내지 않는다 — 0.5.x 앱의 killOwn 이 공유 서버를 건드리지 않게. */
    const val SHARED_PREFIX = 0x7fff

    /**
     * 기기마다 고정된 접두(15비트). 앱은 ANDROID_ID 로, 시험은 고정값으로 만든다. 중계기의 같은 접두 규칙(옛 시청자 닫기)과
     * 로그 폴더(`viewer-logs/<접두>/`)에 쓴다. [SHARED_PREFIX] 는 내지 않는다.
     */
    fun devicePrefix(deviceId: String): Int =
        ((deviceId.hashCode() ushr 17) and PREFIX_MASK).let { if (it == SHARED_PREFIX) SHARED_PREFIX - 1 else it }

    fun prefixHex(devicePrefix: Int): String = String.format("%04x", devicePrefix and PREFIX_MASK)

    fun scidHex(scid: Int): String = String.format("%08x", scid)
}
