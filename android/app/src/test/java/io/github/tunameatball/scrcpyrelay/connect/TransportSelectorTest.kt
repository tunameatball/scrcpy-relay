package io.github.tunameatball.scrcpyrelay.connect

import io.github.tunameatball.scrcpyrelay.scrcpy.Transport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TransportSelectorTest {
    @Test fun udpFallsDownToTcpRelayThenStops() {
        val t = TransportSelector().apply { start(null, choice = TransportPref.UDP) }
        assertEquals(Transport.UDP, t.now)
        assertEquals(Transport.TCP_RELAY, t.fallBack(relayDown = false))
        assertNull(t.fallBack(relayDown = false))
        assertEquals("udp>tcp-relay", t.trail())
    }

    @Test fun relayDownHasNoOtherPath() {
        val t = TransportSelector().apply { start(null, choice = TransportPref.UDP) }
        assertNull(t.fallBack(relayDown = true))
        assertEquals(Transport.UDP, t.now)
        assertEquals("udp", t.trail())
    }

    @Test fun choiceAndForced() {
        assertEquals(Transport.TCP_RELAY, TransportSelector().apply { start(null, choice = TransportPref.TCP) }.now)
        assertEquals(Transport.UDP, TransportSelector().apply { start(Transport.UDP, choice = TransportPref.TCP) }.now)
        // 다시 시작하면 자취도 새로
        val t = TransportSelector().apply { start(null, TransportPref.UDP); fallBack(false); start(null, TransportPref.TCP) }
        assertEquals("tcp-relay", t.trail())
    }

    @Test fun relayAddr() {
        assertEquals("h" to 27300, TransportSelector.relayAddr("h:27300", "x", 1, "fb", 27200))
        assertEquals("r" to 27201, TransportSelector.relayAddr(null, "r", 27201, "fb", 27200))
        assertEquals("fb" to 27200, TransportSelector.relayAddr(null, "", 27200, "fb", 27200))
        assertEquals("fb" to 27200, TransportSelector.relayAddr(null, "r", 0, "fb", 27200))
        assertEquals("fb" to 27200, TransportSelector.relayAddr(null, null, 0, "fb", 27200))
    }
}

class HomeStatusActionTest {
    @Test fun actionOnlyWhenProblem() {
        assertEquals(io.github.tunameatball.scrcpyrelay.R.string.home_action_relay_down, io.github.tunameatball.scrcpyrelay.HomeStatus.actionFor(io.github.tunameatball.scrcpyrelay.relay.RelayStatus.State.NO_RESPONSE))
        assertEquals(io.github.tunameatball.scrcpyrelay.R.string.home_action_relay_down, io.github.tunameatball.scrcpyrelay.HomeStatus.actionFor(io.github.tunameatball.scrcpyrelay.relay.RelayStatus.State.REFUSED))
        assertEquals(io.github.tunameatball.scrcpyrelay.R.string.home_action_adb_down, io.github.tunameatball.scrcpyrelay.HomeStatus.actionFor(io.github.tunameatball.scrcpyrelay.relay.RelayStatus.State.ADB_DOWN))
        for (st in listOf(io.github.tunameatball.scrcpyrelay.relay.RelayStatus.State.OK, io.github.tunameatball.scrcpyrelay.relay.RelayStatus.State.VPN_OFF, io.github.tunameatball.scrcpyrelay.relay.RelayStatus.State.DISABLED, io.github.tunameatball.scrcpyrelay.relay.RelayStatus.State.HIDDEN)) assertNull(io.github.tunameatball.scrcpyrelay.HomeStatus.actionFor(st))
    }
}

class TransportPrefDefaultTest {
    @Test fun defaultIsUdpButSavedTcpStays() {
        assertEquals(TransportPref.UDP, TransportPref.resolve(null)) // 새로 깐 경우
        assertEquals(TransportPref.TCP, TransportPref.resolve("tcp")) // 사용자가 고른 TCP 는 그대로
        assertEquals(TransportPref.UDP, TransportPref.resolve("udp"))
        assertEquals(TransportPref.UDP, TransportPref.resolve("bogus"))
    }
}
