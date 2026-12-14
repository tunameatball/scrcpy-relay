package io.github.tunameatball.scrcpyrelay

import io.github.tunameatball.scrcpyrelay.log.PingParse
import org.junit.Assert.assertEquals
import org.junit.Test

class PingParseTest {
    @Test
    fun parsesToyboxSummary() {
        val out = """PING 1.1.1.1 (1.1.1.1) 56(84) bytes of data.
64 bytes from 1.1.1.1: icmp_seq=1 ttl=57 time=12.0 ms

--- 1.1.1.1 ping statistics ---
25 packets transmitted, 24 received, 4% packet loss, time 4806ms
rtt min/avg/max/mdev = 9.812/12.034/30.120/3.201 ms
"""
        val r = PingParse.parse(out, 0)
        assertEquals(25, r.sent); assertEquals(24, r.received); assertEquals(4, r.lossPct)
        assertEquals("4% 12.0/30.1", r.describe())
    }

    @Test
    fun allLost() {
        val out = "--- 10.0.0.99 ping statistics ---\n25 packets transmitted, 0 received, 100% packet loss, time 4900ms\n"
        assertEquals("100% -/-", PingParse.parse(out, 1).describe())
    }

    @Test
    fun errors() {
        assertEquals("err=not_permitted", PingParse.parse("ping: socket: Permission denied", 2).describe())
        assertEquals("err=bind_failed", PingParse.parse("ping: SO_BINDTODEVICE wlan0: Invalid argument", 2).describe())
        assertEquals("err=exit_2", PingParse.parse("", 2).describe())
    }

    @Test
    fun insaneTimesAndDuplicates() {
        val out = "29 packets transmitted, 1 received, +25 duplicates, 96% packet loss, time 5816ms\n" +
            "rtt min/avg/max/mdev = 0.000/186486560549394.324/8000105353828173.744/2671511.154 ms, pipe 27\n"
        assertEquals("97% -/- dup=25", PingParse.parse(out, 0).describe())
    }
}
