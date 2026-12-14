package io.github.tunameatball.scrcpyrelay.audio

import android.content.SharedPreferences

/**
 * 앱 자체 소리 크기(1.0.8). 받는 쪽(이 앱)에서만 줄인다: Redroid 미디어 볼륨·공유 서버·중계기는 건드리지 않는다
 * (다른 시청자·Redroid 앱에 영향, 작게 압축한 뒤 키우면 음질이 나쁘다). 폰 미디어 볼륨과 따로, 앱에 기억한다.
 *
 * 0~100%(줄이기만), 기본 100%. 귀에 고르게 들리도록 퍼센트를 그대로 곱하지 않고 dB 로: 0% = 무음, 1~100% = −40dB~0dB 를 고르게
 * (70% = −12dB, 50% = −20dB = 0.1배). 재생 스레드는 [current] 만 읽는다(다시 연결 없이 바로 들린다).
 * 웹과 같은 기준: 5% 단위, 20ms 램프, 로그 `Audio gain pct= db=`(바뀔 때), Stats `aud_gain`=곱할 값(0.000~1.000).
 * 그래서 앱·웹이 같은 %에서 같은 크기로 들린다.
 */
object AppGain {
    const val KEY = "audio_gain_pct"
    const val DEFAULT = 100
    const val RANGE_DB = 40.0
    /** 슬라이더 한 칸(%). */
    const val STEP = 5

    /** 지금 설정(%). 화면이 바꾸고 재생 스레드가 읽는다. */
    @Volatile var current: Int = DEFAULT

    /** % → 곱할 값(0..1). */
    fun gainFor(pct: Int): Float = when {
        pct <= 0 -> 0f
        pct >= 100 -> 1f
        else -> Math.pow(10.0, RANGE_DB * (pct / 100.0 - 1.0) / 20.0).toFloat()
    }

    /** 로그용 dB(0% 는 -inf 대신 "mute"). */
    fun dbText(pct: Int): String = if (pct <= 0) "mute" else "%.1f".format(java.util.Locale.ROOT, RANGE_DB * (pct.coerceAtMost(100) / 100.0 - 1.0))

    fun load(p: SharedPreferences): Int = (p.getInt(KEY, DEFAULT).coerceIn(0, 100) / STEP) * STEP
    fun save(p: SharedPreferences, pct: Int) { p.edit().putInt(KEY, pct.coerceIn(0, 100)).apply() }
}

/**
 * 소리 크기를 바꿀 때 딸깍 소리가 나지 않게 [rampFrames] 동안 곱할 값을 고르게 옮긴다(재생 스레드 하나만 쓴다).
 * 100% 에 머물면 아무것도 하지 않는다(소리 길에 일이 붙지 않게).
 */
class GainRamp(private val rampFrames: Int) {
    var gain = 1f; private set
    private var target = 1f
    private var step = 0f

    /** [pcm] 은 [channels] 갈래가 섞인 16비트 PCM. 제자리에서 곱한다. */
    fun apply(pcm: ShortArray, channels: Int, want: Float, length: Int = pcm.size) {
        if (want != target) { target = want; step = (target - gain) / rampFrames }
        if (gain == target && gain == 1f) return
        var i = 0
        while (i < length) {
            if (gain != target) {
                gain += step
                if ((step > 0 && gain > target) || (step < 0 && gain < target)) gain = target
            }
            for (c in 0 until channels) {
                if (i + c < length) pcm[i + c] = Math.round(pcm[i + c] * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            i += channels
        }
    }
}
