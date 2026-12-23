package io.github.tunameatball.scrcpyrelay.log

import org.junit.Assert.assertEquals
import org.junit.Test

class ConfigSnapshotTest {
    @Test fun fixedOrder() {
        val v = ConfigSnapshot.Values(fps = 60, transport = "udp", audioOn = true, codec = "opus", gainPct = 70, compose = true,
            imeOn = null, vpnAuto = true, info = false, logUpload = false)
        assertEquals("snapshot fps=60 transport=udp audio=on codec=opus gain=70 compose=on ime_on=- vpn_auto=on info=off log_upload=off triple_menu=on bitrate_kbps=0 codec_pref=0",
            ConfigSnapshot.line(v))
        assertEquals("snapshot fps=30 transport=tcp audio=off codec=raw gain=0 compose=off ime_on=on vpn_auto=off info=on log_upload=on triple_menu=off bitrate_kbps=15000 codec_pref=1",
            ConfigSnapshot.line(v.copy(fps = 30, transport = "tcp", audioOn = false, codec = "raw", gainPct = 0, compose = false, imeOn = true,
                vpnAuto = false, info = true, logUpload = true, tripleMenu = false, bitrateKbps = 15000, codecPref = 1)))
    }
}
