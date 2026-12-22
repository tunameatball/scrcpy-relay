package io.github.tunameatball.scrcpyrelay.ime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** nonce 핸드셰이크: protocol/ime_vectors.json "auth" 와 같은 답, 한 번 쓰면 지움, 30초, 틀린 꼴. */
class ImeAuthTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun vec(key: String): String {
        val txt = java.io.File("../../protocol/ime_vectors.json").readText()
        val auth = txt.substringAfter("\"auth\"")
        return Regex("\"$key\": \"([0-9a-z-]+)\"").find(auth)!!.groupValues[1]
    }

    @Before fun reset() = ImeAuth.resetForTest()

    @Test fun macMatchesSharedVector() {
        assertEquals("rv-ime-auth-v1", vec("label"))
        val mac = ImeAuth.mac(ImeAuth.parseHex(vec("nonce"))!!, ImeAuth.parseHex(vec("challenge"))!!)
        assertEquals(vec("mac"), hex(mac))
    }

    @Test fun answerOnceThenNone() {
        assertTrue(ImeAuth.put(vec("nonce"), 1_000))
        val c = ImeAuth.parseHex(vec("challenge"))!!
        assertEquals(vec("mac"), hex(ImeAuth.answer(c, 2_000)!!))
        // 한 번 쓰면 지운다: 같은 nonce 로 두 번째 연결은 답할 수 없다.
        assertNull(ImeAuth.answer(c, 2_001))
    }

    @Test fun noNonceNoAnswer() {
        assertNull(ImeAuth.answer(ByteArray(16), 0))
    }

    @Test fun staleNonceDropped() {
        assertTrue(ImeAuth.put(vec("nonce"), 1_000))
        assertNull(ImeAuth.answer(ByteArray(16), 1_000 + ImeAuth.NONCE_TTL_MS + 1))
        assertNull(ImeAuth.answer(ByteArray(16), 1_000)) // 낡아 버린 뒤에도 남지 않는다
    }

    /** 받을 때도 답할 때도(맞은 값·틀린 값 모두) 로그는 정해진 낱말뿐이다: nonce·도전값·답이 실리지 않는다. */
    @Test fun logsNeverCarryValues() {
        android.util.Log.lines.clear()
        val c = ImeAuth.parseHex(vec("challenge"))!!
        NonceReceiver.accept(vec("nonce"), 0)
        assertEquals(vec("mac"), hex(ImeLink.authReply(c, 1)))
        assertEquals(0, ImeLink.authReply(c, 2).size)
        NonceReceiver.accept(vec("nonce").uppercase() + "x", 3)
        NonceReceiver.accept(null, 4)
        assertEquals(listOf("nonce_set", "auth answer", "auth no_nonce", "nonce_bad", "nonce_bad"), android.util.Log.lines)
    }

    @Test fun badChallengeLengthStillConsumes() {
        assertTrue(ImeAuth.put(vec("nonce"), 0))
        assertNull(ImeAuth.answer(ByteArray(15), 1))
        assertNull(ImeAuth.answer(ByteArray(16), 2))
    }

    @Test fun badNonceRejected() {
        assertFalse(ImeAuth.put(null, 0))
        assertFalse(ImeAuth.put("", 0))
        assertFalse(ImeAuth.put("00", 0))                       // 짧다
        assertFalse(ImeAuth.put("G".repeat(64), 0))             // 16진 아님
        assertFalse(ImeAuth.put("AA".repeat(32), 0))            // 대문자는 받지 않는다(중계기는 소문자)
        assertFalse(ImeAuth.put("00".repeat(33), 0))            // 길다
        assertNull(ImeAuth.answer(ByteArray(16), 1))
        val n = ByteArray(32) { it.toByte() }
        assertTrue(ImeAuth.put(hex(n), 0))
        assertArrayEquals(ImeAuth.mac(n, ByteArray(16)), ImeAuth.answer(ByteArray(16), 1))
    }
}
