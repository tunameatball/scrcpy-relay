package io.github.tunameatball.scrcpyrelay.log

import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Test

class SoundStateTest {
    @Test fun devFormat() {
        assertEquals("music_vol=5/15 ringer=normal audio_out=speaker",
            SoundState.format(5, 15, AudioManager.RINGER_MODE_NORMAL, listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)))
        assertEquals("music_vol=0/15 ringer=silent audio_out=bt",
            SoundState.format(0, 15, AudioManager.RINGER_MODE_SILENT, listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)))
        assertEquals("music_vol=3/15 ringer=vibrate audio_out=-", SoundState.format(3, 15, AudioManager.RINGER_MODE_VIBRATE, emptyList()))
    }

    @Test fun outputKinds() {
        assertEquals("wired", SoundState.kind(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertEquals("usb", SoundState.kind(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertEquals("bt", SoundState.kind(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertEquals("speaker", SoundState.kind(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE))
        assertEquals("other999", SoundState.kind(999))
    }

    @Test fun startLineFormat() {
        assertEquals("vol=5/15 vol_db=-23.4 muted=false ringer=normal dev=speaker track_gain=1.0",
            SoundState.startLine(5, 15, -23.4f, false, AudioManager.RINGER_MODE_NORMAL, listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER), 1.0f))
        assertEquals("vol=0/15 vol_db=- muted=true ringer=silent dev=bt track_gain=1.0",
            SoundState.startLine(0, 15, null, true, AudioManager.RINGER_MODE_SILENT, listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP), 1.0f))
    }
}
