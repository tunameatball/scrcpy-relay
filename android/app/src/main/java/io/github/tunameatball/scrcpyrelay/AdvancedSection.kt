package io.github.tunameatball.scrcpyrelay

import android.content.SharedPreferences
import android.view.View
import androidx.activity.ComponentActivity
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.log.LogSync

/**
 * 설정 화면의 '앱' 묶음(0.3.1 에서 MainActivity 에서 나눔): 소리·소리 압축, 진단 로그를 중계기로 보내기(기본 끔).
 * 진단 로그 보내기가 꺼져 있으면 정보 묶음의 [로그 보내기] 줄도 숨긴다.
 */
class AdvancedSection(private val a: ComponentActivity, private val prefs: SharedPreferences) {
    init {
        a.findViewById<android.widget.Switch>(R.id.audio_on).apply {
            isChecked = prefs.getBoolean(ViewerActivity.KEY_AUDIO, true)
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean(ViewerActivity.KEY_AUDIO, on).apply()
                AppLog.i("Config", "audio_setting_changed to=${if (on) "on" else "off"} where=main")
            }
        }
        a.findViewById<android.widget.RadioGroup>(R.id.audio_codec).apply {
            check(when (ViewerActivity.audioCodecPref(prefs)) { "flac" -> R.id.audio_codec_flac; "opus" -> R.id.audio_codec_opus; else -> R.id.audio_codec_raw })
            setOnCheckedChangeListener { _, id ->
                val v = when (id) { R.id.audio_codec_flac -> "flac"; R.id.audio_codec_opus -> "opus"; else -> "raw" }
                // 이 기기가 받을 소리(0.6.0): 중계기가 시청자마다 바꿔 보낸다. 다른 시청자·공유 서버에는 걸리지 않는다.
                prefs.edit().putString(ViewerActivity.KEY_AUDIO_CODEC, v).apply()
                AppLog.i("Config", "audio_codec_changed to=$v where=settings")
            }
        }
        a.findViewById<android.widget.Switch>(R.id.log_upload).apply {
            isChecked = LogSync.isEnabled(a)
            setOnCheckedChangeListener { _, on ->
                LogSync.setEnabled(a, on)
                renderSendLog()
            }
        }
        renderSendLog()
    }

    /** [로그 보내기](표시 남기고 바로 올리기)는 진단 로그 보내기가 켜져 있을 때만 보인다. */
    private fun renderSendLog() {
        a.findViewById<View?>(R.id.settings_send_log_row)?.visibility = if (LogSync.isEnabled(a)) View.VISIBLE else View.GONE
    }
}
