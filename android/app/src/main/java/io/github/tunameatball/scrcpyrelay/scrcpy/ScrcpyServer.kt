package io.github.tunameatball.scrcpyrelay.scrcpy

/**
 * scrcpy 서버(v5.0.1) 관련 값. 서버는 중계기가 띄우고 끝낸다(protocol/PROTOCOL.md "공유 서버·attach").
 * 여기엔 기기 접두와 로그용 16진 글만 있다. 안드로이드 API 를 쓰지 않아 JVM 시험에서도 돈다.
 */
object ScrcpyServer {
    const val VERSION = "5.0.1"

    private const val PREFIX_MASK = 0x7fff
    /** 중계기 공유 서버가 쓰는 접두(scid 0x7fffXXXX). 기기 접두는 이 값을 내지 않는다(중계기가 접두로 시청자를 가를 때 공유 서버와 섞이지 않게). */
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
