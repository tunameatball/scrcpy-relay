package io.github.tunameatball.scrcpyrelay.connect

import io.github.tunameatball.scrcpyrelay.quietly
import android.content.SharedPreferences
import io.github.tunameatball.scrcpyrelay.relay.RelayProtocol
import io.github.tunameatball.scrcpyrelay.relay.RelayStatus
import io.github.tunameatball.scrcpyrelay.relay.RelayStatus.Probe
import io.github.tunameatball.scrcpyrelay.relay.RelayStatus.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket

class EndpointsTest {
    @Test fun validateHostAndPort() {
        listOf("192.0.2.10", "0.0.0.0", "255.255.255.255", "redroid", "relay.lan", "a.b-c.d").forEach { assertTrue(it, Validate.host(it)) }
        listOf("", "192.0.2", "192.0.2.256", "192.0.2.01", "1.2.3.4.5", "-bad", "bad-", "a..b", "has space", "192.0.2.10:5555", "x".repeat(64)).forEach {
            assertFalse(it, Validate.host(it))
        }
        assertEquals(5555, Validate.port("5555")); assertEquals(1, Validate.port("1")); assertEquals(65535, Validate.port(" 65535 "))
        listOf("", "0", "65536", "-1", "12a", "999999").forEach { assertNull(it, Validate.port(it)) }
    }

    @Test fun defaults() {
        assertTrue(Endpoints().isDefault)
        assertFalse(Endpoints(port = 27300).isDefault)
        assertEquals("${Endpoints.DEFAULT_HOST}:27200", Endpoints().relay)
        assertEquals("${Endpoints.DEFAULT_HOST}:27200", Endpoints().text)
    }

    @Test fun prefsRoundTrip() {
        val p = FakePrefs()
        EndpointPrefs.save(p, Endpoints("192.168.1.5", 27200))
        assertEquals(Endpoints("192.168.1.5", 27200), EndpointPrefs.load(p))
        EndpointPrefs.save(p, Endpoints("192.0.2.11", 27201))
        assertEquals(Endpoints("192.0.2.11", 27201), EndpointPrefs.load(p))
        assertEquals(Endpoints(), EndpointPrefs.load(FakePrefs())) // 아무것도 없으면 기본값
    }

    @Test fun relayStatusClassification() {
        fun c(probe: Probe?, vpn: Boolean = true, enabled: Boolean = true, valid: Boolean = true) = RelayStatus.classify(enabled, valid, vpn, probe)
        assertEquals(State.HIDDEN, c(null, valid = false).state)
        assertEquals(State.DISABLED, c(null, enabled = false).state)
        assertEquals(RelayStatus.Status(State.OK, 23), c(Probe.Reply(23, "proto=1 adb=ok sessions=0")))
        assertEquals(State.OK, c(Probe.Reply(30, "sessions=0 adb_streams=0 goroutines=5")).state) // proto·adb 칸 없음
        assertEquals(State.ADB_DOWN, c(Probe.Reply(30, "proto=1 adb=unreachable sessions=0")).state)
        assertEquals(State.ADB_AUTH, c(Probe.Reply(30, "proto=1 adb=unauthorized sessions=0")).state)
        assertEquals(State.ADB_KEY, c(Probe.Reply(30, "proto=1 adb=key_error sessions=0")).state)
        assertEquals(State.VERSION, c(Probe.Reply(30, "proto=2 adb=ok")).state)
        assertEquals(State.NO_RESPONSE, c(Probe.Timeout).state)
        assertEquals(State.REFUSED, c(Probe.Refused).state)
        assertEquals(State.VPN_OFF, c(Probe.Timeout, vpn = false).state)
        assertEquals(State.REFUSED, c(Probe.Refused, vpn = false).state) // 거부는 호스트가 답한 것
        assertEquals(State.OK, c(Probe.Reply(5, "proto=1 adb=ok"), vpn = false).state) // 닿았으면 VPN 과 상관없이
    }

    @Test fun probeAgainstLocalSockets() {
        // 닫힌 포트 → 꺼져 있음
        val free = ServerSocket(0).use { it.localPort }
        assertEquals(Probe.Refused, RelayStatus.probe("127.0.0.1", free, 1_000))
        // 답하지 않는 서버 → 응답 없음
        ServerSocket(0).use { silent ->
            Thread { quietly { silent.accept().use { Thread.sleep(2_000) } } }.start()
            assertEquals(Probe.Timeout, RelayStatus.probe("127.0.0.1", silent.localPort, 500))
        }
        // HEALTH_OK 를 주는 서버 → 답
        ServerSocket(0).use { ok ->
            Thread {
                ok.accept().use { s ->
                    RelayProtocol.readFrame(DataInputStream(s.getInputStream()))
                    RelayProtocol.writeFrame(DataOutputStream(s.getOutputStream()), RelayProtocol.T_HEALTH_OK, "proto=1 adb=ok".toByteArray())
                }
            }.start()
            val r = RelayStatus.probe("127.0.0.1", ok.localPort, 1_000)
            assertTrue(r is Probe.Reply && r.body == "proto=1 adb=ok")
        }
    }
}

/** 시험용 메모리 SharedPreferences. */
class FakePrefs : SharedPreferences {
    private val m = HashMap<String, Any?>()
    override fun getAll(): MutableMap<String, *> = m
    override fun getString(k: String, d: String?) = m[k] as String? ?: d
    override fun getStringSet(k: String, d: MutableSet<String>?) = d
    override fun getInt(k: String, d: Int) = m[k] as Int? ?: d
    override fun getLong(k: String, d: Long) = m[k] as Long? ?: d
    override fun getFloat(k: String, d: Float) = m[k] as Float? ?: d
    override fun getBoolean(k: String, d: Boolean) = m[k] as Boolean? ?: d
    override fun contains(k: String) = m.containsKey(k)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        override fun putString(k: String, v: String?) = apply { m[k] = v }
        override fun putStringSet(k: String, v: MutableSet<String>?) = apply { m[k] = v }
        override fun putInt(k: String, v: Int) = apply { m[k] = v }
        override fun putLong(k: String, v: Long) = apply { m[k] = v }
        override fun putFloat(k: String, v: Float) = apply { m[k] = v }
        override fun putBoolean(k: String, v: Boolean) = apply { m[k] = v }
        override fun remove(k: String) = apply { m.remove(k) }
        override fun clear() = apply { m.clear() }
        override fun commit() = true
        override fun apply() {}
    }
}

class EndpointsInputTest {
    @Test fun readOneField() {
        org.junit.Assert.assertEquals(Endpoints("192.0.2.10", 27200), EndpointsInput.read(" 192.0.2.10:27200 "))
        org.junit.Assert.assertEquals(Endpoints("192.0.2.10", 27200), EndpointsInput.read("192.0.2.10")) // 포트를 빼면 27200
        org.junit.Assert.assertEquals(Endpoints("relay.example.com", 27300), EndpointsInput.read("Relay.Example.COM:27300"))
        org.junit.Assert.assertNull(EndpointsInput.read(""))
        org.junit.Assert.assertNull(EndpointsInput.read("bad host!"))
        org.junit.Assert.assertNull(EndpointsInput.read("192.0.2.10:70000"))
        org.junit.Assert.assertNull(EndpointsInput.read("192.0.2.10:"))
    }

    @Test fun parseReasons() {
        fun why(t: String) = (HostPort.parse(t) as? HostPort.Parsed.Bad)?.why
        org.junit.Assert.assertEquals("empty", why("  "))
        org.junit.Assert.assertEquals("host", why("http://relay.example.com"))
        org.junit.Assert.assertEquals("host", why("::1"))
        org.junit.Assert.assertEquals("host", why("a b:27200"))
        org.junit.Assert.assertEquals("host", why("192.0.2.256"))
        org.junit.Assert.assertEquals("port", why("relay.example.com:abc"))
        org.junit.Assert.assertEquals("port", why("relay.example.com:0"))
        org.junit.Assert.assertNull(why("localhost:1"))
    }
}

class HostResolverTest {
    private fun setup(lookup: (String) -> String?): MutableMap<String, Pair<String, Long>> {
        val saved = HashMap<String, Pair<String, Long>>()
        HostResolver.clearForTest()
        HostResolver.store = object : HostResolver.Store {
            override fun get(host: String) = saved[host]
            override fun put(host: String, ip: String, at: Long) { saved[host] = ip to at }
        }
        HostResolver.lookupFn = lookup
        return saved
    }

    @Test fun literalCacheFallback() {
        val saved = setup { h -> if (h == "relay.example.com") "192.0.2.10" else throw java.net.UnknownHostException(h) }
        org.junit.Assert.assertEquals(HostResolver.How.LITERAL, HostResolver.forConnect("10.0.2.2").how)
        val first = HostResolver.forConnect("relay.example.com")
        org.junit.Assert.assertEquals(HostResolver.How.OK, first.how); org.junit.Assert.assertEquals("192.0.2.10", first.ip)
        org.junit.Assert.assertEquals("192.0.2.10", saved["relay.example.com"]!!.first) // 저장
        val second = HostResolver.forConnect("relay.example.com")
        org.junit.Assert.assertEquals(HostResolver.How.CACHE, second.how) // 기다리지 않는다
        // 모르는 이름: 캐시 없음 → IP 없음(엉뚱한 곳에 붙지 않게)
        val bad = HostResolver.forConnect("typo.example")
        org.junit.Assert.assertNull(bad.ip); org.junit.Assert.assertEquals("unknown_host", bad.why)
    }

    @Test fun timeoutUsesLastOrOldAddress() {
        setup { Thread.sleep(5_000); "1.2.3.4" }
        val t0 = System.nanoTime()
        val r = HostResolver.forConnect(Endpoints.DEFAULT_HOST)
        val ms = (System.nanoTime() - t0) / 1_000_000
        // 기본 이름은 FALLBACK_IP(빌드 때 정함)로, 비어 있으면 IP 없음.
        if (Endpoints.FALLBACK_IP.isEmpty()) { org.junit.Assert.assertEquals(HostResolver.How.FAIL, r.how); org.junit.Assert.assertNull(r.ip) }
        else { org.junit.Assert.assertEquals(HostResolver.How.FALLBACK, r.how); org.junit.Assert.assertEquals(Endpoints.FALLBACK_IP, r.ip) }
        org.junit.Assert.assertEquals("timeout", r.why)
        org.junit.Assert.assertTrue("ms=$ms", ms in 1_400..2_500)
        // 앞서 풀린 주소가 있으면 실패해도 그것
        val saved = setup { throw java.net.UnknownHostException(it) }
        saved["relay.example.com"] = "192.0.2.19" to 0L
        org.junit.Assert.assertEquals("192.0.2.19", HostResolver.resolveNow("relay.example.com").ip)
        org.junit.Assert.assertEquals("192.0.2.19", HostResolver.cached("relay.example.com").ip)
    }
}
