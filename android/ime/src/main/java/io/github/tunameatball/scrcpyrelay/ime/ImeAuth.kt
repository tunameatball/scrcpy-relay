package io.github.tunameatball.scrcpyrelay.ime

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 이름 선점 대책(protocol/PROTOCOL.md "Nonce handshake"): 중계기가 "rv-ime 에 붙은 것이 우리 입력기인가" 를 확인한다.
 *
 * 1. 중계기는 소켓을 연 뒤 새 nonce(32바이트)를 `am broadcast -n io.github.tunameatball.scrcpyrelay.ime/.NonceReceiver --es n <hex>` 로 보낸다.
 *    받는 쪽([NonceReceiver])은 INJECT_EVENTS(서명 권한, shell·root 만 가짐)를 가진 쪽에서만 받는다. 명시 컴포넌트라 다른 앱은 이 값을 볼 수 없다.
 * 2. 중계기가 소켓으로 도전값(16바이트, [Wire.T_AUTH])을 보내면, 입력기는 `HMAC-SHA256(key=nonce, "rv-ime-auth-v1" ‖ 도전값)`(32바이트)을
 *    [Wire.T_AUTH_MAC] 로 답한다. nonce 가 없거나 낡았으면 빈 답을 보낸다. 이름을 먼저 차지한 다른 앱은 nonce 를 모르니 답할 수 없다.
 *
 * nonce 는 한 번 쓰면 지운다([take]). [NONCE_TTL_MS] 가 지나도 버린다. 값은 로그에 남기지 않는다. 안드로이드 없이 시험한다.
 */
object ImeAuth {
    const val NONCE_BYTES = 32
    const val CHALLENGE_BYTES = 16
    /** 중계기는 nonce 를 보낸 셸(5초까지)이 끝나면 바로 도전값을 보낸다. 느린 기기의 여유를 더해 30초, 그 뒤엔 쓰일 일이 없어 버린다. */
    const val NONCE_TTL_MS = 30_000L
    private val LABEL = "rv-ime-auth-v1".toByteArray()

    private var nonce: ByteArray? = null
    private var at = 0L

    /** NonceReceiver 가 받은 값. 64자 소문자 16진이 아니면 버리고 false. [nowMs] 는 elapsedRealtime. */
    @Synchronized fun put(hex: String?, nowMs: Long): Boolean {
        val b = parseHex(hex) ?: return false
        if (b.size != NONCE_BYTES) return false
        nonce = b
        at = nowMs
        return true
    }

    /** 도전값에 답한다(nonce 를 한 번 쓰고 지운다). nonce 가 없거나 [NONCE_TTL_MS] 가 지났거나 도전값 길이가 틀리면 null. */
    @Synchronized fun answer(challenge: ByteArray, nowMs: Long): ByteArray? {
        val n = nonce ?: return null
        nonce = null
        if (nowMs - at !in 0..NONCE_TTL_MS || challenge.size != CHALLENGE_BYTES) return null
        return mac(n, challenge)
    }

    @Synchronized fun resetForTest() { nonce = null; at = 0 }

    fun mac(nonce: ByteArray, challenge: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(nonce, "HmacSHA256"))
        m.update(LABEL)
        return m.doFinal(challenge)
    }

    fun parseHex(s: String?): ByteArray? {
        if (s == null || s.length % 2 != 0 || s.length > 2 * NONCE_BYTES) return null
        if (s.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
