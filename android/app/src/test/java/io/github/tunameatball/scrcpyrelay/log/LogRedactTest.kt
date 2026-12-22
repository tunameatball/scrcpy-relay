package io.github.tunameatball.scrcpyrelay.log

import org.junit.Assert.assertEquals
import org.junit.Test

class LogRedactTest {
    private val keep = setOf("10.0.0.1")

    /** 예외 메시지에 폰의 LAN 주소가 든 꼴. */
    @Test fun phoneLanAddressInExceptionIsReplacedServerKept() {
        val line = """Connect fail err=ConnectException msg="failed to connect to /10.0.0.1 (port 27200) from /192.168.0.19 (port 41234) after 5000ms""""
        assertEquals("""Connect fail err=ConnectException msg="failed to connect to /10.0.0.1 (port 27200) from /lan (port 41234) after 5000ms"""", LogRedact.redact(line, keep))
    }

    @Test fun classes() {
        assertEquals("a=lan b=lan c=lan d=cgnat e=public f=lan", LogRedact.redact("a=10.0.0.5 b=172.20.1.1 c=192.168.0.1 d=100.72.3.4 e=8.8.8.8 f=169.254.1.2", keep))
        assertEquals("inet=1.1.1.1 any=0.0.0.0 lo=127.0.0.1", LogRedact.redact("inet=1.1.1.1 any=0.0.0.0 lo=127.0.0.1", keep))
        assertEquals("srv=10.0.0.99", LogRedact.redact("srv=10.0.0.99", setOf("10.0.0.99")))
    }

    @Test fun nonAddressesUntouched() {
        val s = "App start version=0.1.20 code=21 wg_ver=1.0.20260315 t=08:15:53.123 gap=1.5 x=300.1.2.3 pkts=1.2.3.4.5"
        assertEquals(s, LogRedact.redact(s, keep))
        val st = "at android.os.Looper.loop(Looper.java:288) android::Looper::pollOnce"
        assertEquals(st, LogRedact.redact(st, keep))
    }

    @Test fun ipv6() {
        assertEquals("from /v6 to v6 and v6", LogRedact.redact("from /fe80::1c2b:3cff:fe4d:5e6f%wlan0 to 2001:db8:0:0:0:0:0:1 and ::1", keep))
        assertEquals("mapped ::ffff:lan", LogRedact.redact("mapped ::ffff:192.168.0.3", keep))
    }
}
