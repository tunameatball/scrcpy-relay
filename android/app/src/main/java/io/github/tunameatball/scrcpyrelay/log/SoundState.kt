package io.github.tunameatball.scrcpyrelay.log

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * 폰의 소리 상태(0.1.23): 미디어 볼륨, 벨소리 모드, 지금 미디어가 나가는 장치. 0.1.22 에서 소리가 안 들렸는데
 * aud_rms_dbfs 는 -40~-44 였다 — 폰 볼륨이 로그에 없어 까닭을 가르지 못했다. 권한이 필요 없다.
 */
object SoundState {
    /** Dev 줄 꼴: `music_vol=5/15 ringer=normal audio_out=speaker`. */
    fun format(musicCur: Int, musicMax: Int, ringerMode: Int, outTypes: List<Int>): String =
        "music_vol=$musicCur/$musicMax ringer=${ringer(ringerMode)} audio_out=${output(outTypes)}"

    fun ringer(mode: Int): String = when (mode) {
        AudioManager.RINGER_MODE_NORMAL -> "normal"
        AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
        AudioManager.RINGER_MODE_SILENT -> "silent"
        else -> "?$mode"
    }

    /** 미디어가 나가는 장치 종류(여럿이면 첫 것). 없으면 `-`. */
    fun output(types: List<Int>): String = types.firstOrNull()?.let { kind(it) } ?: "-"

    fun kind(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "speaker"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST, AudioDeviceInfo.TYPE_HEARING_AID -> "bt"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_LINE_ANALOG -> "wired"
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "usb"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "hdmi"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "submix"
        else -> "other$type"
    }

    /** 바깥 장치가 붙어 있으면 미디어는 그리로 간다고 본다(API 33 미만에서 쓰는 어림). */
    private val PRIORITY = listOf("bt", "wired", "usb", "hdmi", "speaker")

    /** 미디어(USAGE_GAME 과 같은 STREAM_MUSIC)가 나가는 장치 종류들. API 33+ 는 실제 경로, 그 아래는 붙은 장치에서 어림한다. */
    fun outputTypes(am: AudioManager): List<Int> {
        if (Build.VERSION.SDK_INT >= 33) {
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build()
            val routed = runCatching { am.getAudioDevicesForAttributes(attrs).map { it.type } }.getOrNull()
            if (!routed.isNullOrEmpty()) return routed
        }
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        return outs.sortedBy { t -> PRIORITY.indexOf(kind(t)).let { if (it < 0) PRIORITY.size else it } }.take(1)
    }

    /** 지금 상태 한 토막. */
    fun current(context: Context): String {
        val am = context.getSystemService(AudioManager::class.java)
        val types = outputTypes(am)
        return format(am.getStreamVolume(AudioManager.STREAM_MUSIC), am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), am.ringerMode, types)
    }

    /**
     * Audio start 때 한 줄: `vol=5/15 vol_db=-23.4 muted=false ringer=normal dev=speaker track_gain=1.0`.
     * vol_db 는 이 장치에서 미디어 볼륨 단계가 내는 감쇠(dB). track_gain 은 앱 AudioTrack 의 소리 크기(바꾸지 않아 1.0).
     */
    fun startLine(context: Context, trackGain: Float): String {
        val am = context.getSystemService(AudioManager::class.java)
        val types = outputTypes(am)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val db = runCatching { am.getStreamVolumeDb(AudioManager.STREAM_MUSIC, cur, types.firstOrNull() ?: AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) }
            .getOrNull()?.takeIf { !it.isNaN() && !it.isInfinite() }
        return startLine(cur, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), db, am.isStreamMute(AudioManager.STREAM_MUSIC),
            am.ringerMode, types, trackGain)
    }

    fun startLine(cur: Int, max: Int, db: Float?, muted: Boolean, ringerMode: Int, types: List<Int>, trackGain: Float): String =
        "vol=$cur/$max vol_db=${db?.let { "%.1f".format(java.util.Locale.ROOT, it) } ?: "-"} muted=$muted ringer=${ringer(ringerMode)} " +
            "dev=${output(types)} track_gain=${"%.1f".format(java.util.Locale.ROOT, trackGain)}"
}
