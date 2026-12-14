package io.github.tunameatball.scrcpyrelay.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 앱 소리 크기: dB 곡선, 딸깍 없는 램프, 기억. */
class AppGainTest {
    private fun db(g: Float) = 20 * Math.log10(g.toDouble())

    @Test fun curve() {
        assertEquals(0f, AppGain.gainFor(0), 0f) // 무음
        assertEquals(1f, AppGain.gainFor(100), 0f)
        assertEquals(-20.0, db(AppGain.gainFor(50)), 0.01) // 가운데 = −20dB
        assertEquals(-10.0, db(AppGain.gainFor(75)), 0.01)
        assertEquals(-39.6, db(AppGain.gainFor(1)), 0.01) // 1% 도 0 이 아니다
        assertEquals(1f, AppGain.gainFor(150), 0f) // 100% 위는 없다(이번엔 줄이기만)
        assertEquals(0f, AppGain.gainFor(-5), 0f)
        // 고르게 커진다(뒤집히지 않음)
        for (p in 1..100) assertTrue(AppGain.gainFor(p) > AppGain.gainFor(p - 1))
    }

    @Test fun rampHasNoStep() {
        val r = GainRamp(rampFrames = 960) // 20ms
        val full = ShortArray(240 * 2) { 10_000 }
        r.apply(full, 2, 1f)
        assertTrue(full.all { it.toInt() == 10_000 }) // 100% 그대로
        // 100% → 0%: 한 프레임마다 1/960 씩만 줄어든다(딸깍 없음), 20ms 뒤 0.
        var prev = 10_000
        var maxJump = 0
        repeat(8) {
            val c = ShortArray(240 * 2) { 10_000 }
            r.apply(c, 2, 0f)
            for (i in c.indices step 2) {
                assertEquals(c[i], c[i + 1]) // 두 갈래 같게
                maxJump = maxOf(maxJump, prev - c[i]); prev = c[i].toInt()
            }
        }
        assertEquals(0f, r.gain, 0f)
        assertEquals(0, prev)
        assertTrue("max_jump=$maxJump", maxJump <= 11) // 10000/960 ≈ 10.4
        // 0% → 50%: 바로 뛰지 않는다.
        val c = ShortArray(240 * 2) { 10_000 }
        r.apply(c, 2, AppGain.gainFor(50))
        assertTrue(c[0] < 20)
    }

    @Test fun rememberedAndClamped() {
        val p = io.github.tunameatball.scrcpyrelay.connect.FakePrefs()
        assertEquals(100, AppGain.load(p)) // 기본 100%
        AppGain.save(p, 35)
        assertEquals(35, AppGain.load(p))
        AppGain.save(p, 140)
        assertEquals(100, AppGain.load(p))
    }
}

class AppGainLogTest {
    @org.junit.Test fun dbTextMatchesWeb() {
        org.junit.Assert.assertEquals("0.0", AppGain.dbText(100))
        org.junit.Assert.assertEquals("-12.0", AppGain.dbText(70))
        org.junit.Assert.assertEquals("-20.0", AppGain.dbText(50))
        org.junit.Assert.assertEquals("-36.0", AppGain.dbText(10))
        org.junit.Assert.assertEquals("mute", AppGain.dbText(0))
    }
}
