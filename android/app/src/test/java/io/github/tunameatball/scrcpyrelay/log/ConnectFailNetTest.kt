package io.github.tunameatball.scrcpyrelay.log

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectFailNetTest {
    /** `Connect fail` 에 붙이는 망 칸: 고른 칸만 정한 차례로, 없는 칸은 뺀다. */
    @Test fun picksFields() {
        val net = "transport=cellular+vpn vpn=true down_kbps=1000 cell=LTE level=3 dbm=-95 lte_rsrp=-95 iface=tun0"
        val keys = listOf("transport", "vpn", "rssi", "cell", "level", "dbm")
        assertEquals("transport=cellular+vpn vpn=true cell=LTE level=3 dbm=-95", DeviceMonitor.pickFields(net, keys))
        assertEquals("transport=none", DeviceMonitor.pickFields("transport=none", keys))
        assertEquals("transport=-", DeviceMonitor.pickFields("", keys))
    }
}
