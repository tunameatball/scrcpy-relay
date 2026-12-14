package io.github.tunameatball.scrcpyrelay.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

/**
 * 닿는지 보기([WgPath], VPN 자동 켜기가 꺼져 있을 때의 길)를 부르는 쪽마다(연결·다시 연결·업데이트 확인) 본다.
 * 1.0.2 부터 이 길은 VPN 을 켜지 않는다. 길 데우기([Warmup])는 가짜 시계로 본다.
 */
class WgPathTest {
    /** [rtts] 는 데우기 한 번에 걸릴 ms 를 차례로(다 쓰면 마지막 값). 시간 초과보다 길면 실패(null). */
    class FakePort(
        var reachable: Boolean = false,
        var vpnUp: Boolean = reachable, // 닿으면 보통 VPN 으로 닿는다
        var sinceUp: Pair<Long, String>? = null,
        val rtts: List<Long> = listOf(50),
        /** 안 닿을 때 시간 초과 대신 연결 거절(ECONNREFUSED)을 낸다(사내 Wi-Fi·중계기만 내려감). */
        val refuse: Boolean = false,
    ) : WgPath.Port {
        val events = mutableListOf<String>()
        val logs = mutableListOf<String>()
        var now = 0L
        private var probes = 0
        override val target = "host=h port=5555"
        override fun reach(): Throwable? {
            events += "reach"
            return when {
                reachable -> null
                refuse -> java.net.ConnectException("failed to connect to /10.0.0.1 (port 27200): isConnected failed: ECONNREFUSED (Connection refused)")
                else -> SocketTimeoutException("t")
            }
        }
        override fun vpnUp() = vpnUp
        override fun sinceVpnUp() = sinceUp
        override fun nowMs() = now
        override fun sleep(ms: Long) { now += ms }
        override fun probeMs(timeoutMs: Int): Long? {
            events += "probe"
            val rtt = rtts[minOf(probes++, rtts.size - 1)]
            return if (rtt > timeoutMs) { now += timeoutMs; null } else { now += rtt; rtt }
        }
        override fun log(tag: String, fields: String) { logs += "$tag $fields" }
        fun probes() = events.count { it == "probe" }
    }

    private fun connect(stages: MutableList<WgPath.Stage>? = null) =
        WgPath.Request("connect", WgPath.Purpose.VIEW, onStage = { stages?.add(it) })
    private fun reconnect() = WgPath.Request("reconnect", WgPath.Purpose.VIEW)
    private val probe = WgPath.Request("probe", WgPath.Purpose.PROBE)

    // ── 닿는지 보기 ─────────────────────────────

    @Test
    fun connectAlreadyReachableOpens() {
        val p = FakePort(reachable = true, vpnUp = true)
        val stages = mutableListOf<WgPath.Stage>()
        val r = WgPath.ensure(p, connect(stages))
        assertEquals(WgPath.Outcome.REACHABLE, r.outcome)
        assertEquals("not_needed", r.wg)
        assertNull(r.firstError)
        assertEquals(listOf("reach"), p.events) // VPN 이 막 올라온 게 아니면 데우지 않는다
        assertEquals("skipped", r.warm!!.result)
        assertTrue(stages.isEmpty())
        assertTrue(p.logs.first(), p.logs.first().startsWith("Connect reach ok host=h port=5555 who=connect ms=0 result=ok"))
    }

    /** 안 닿으면 켜지 않고 처음 예외를 돌려준다(부르는 쪽이 auto_off 로 안내한다). */
    @Test
    fun unreachableReturnsFirstErrorWithoutTurningOn() {
        val p = FakePort(vpnUp = false)
        val stages = mutableListOf<WgPath.Stage>()
        val r = WgPath.ensure(p, connect(stages))
        assertEquals(WgPath.Outcome.UNREACHABLE, r.outcome)
        assertEquals("unreachable", r.wg)
        assertTrue(r.firstError is SocketTimeoutException)
        assertNull(r.warm)
        assertEquals(listOf("reach"), p.events)
        assertTrue(stages.isEmpty())
        assertTrue(p.logs.single(), p.logs.single().startsWith("Connect reach fail host=h port=5555 err=SocketTimeoutException who=connect ms=0 result="))
    }

    @Test
    fun probeNeverLogsOrWarms() {
        val ok = FakePort(reachable = true, sinceUp = 0L to "app")
        val r = WgPath.ensure(ok, probe)
        assertTrue(r.reachable)
        assertNull(r.warm)
        assertEquals(listOf("reach"), ok.events)
        assertTrue(ok.logs.isEmpty()) // 보기가 아닌 확인은 Connect 줄을 남기지 않는다
        val no = FakePort()
        assertEquals(WgPath.Outcome.UNREACHABLE, WgPath.ensure(no, probe).outcome)
        assertTrue(no.logs.isEmpty())
    }

    @Test
    fun resultWgValues() {
        assertEquals("embedded_consent_needed", WgPath.Result(WgPath.Outcome.CONSENT_NEEDED).wg)
        assertEquals("embedded_switch_needed", WgPath.Result(WgPath.Outcome.SWITCH_NEEDED).wg)
        assertNull(WgPath.Result(WgPath.Outcome.REACHABLE).route)
    }

    // ── 길 데우기 ───────────────────────────────

    /** 0.1.23 실기기: 다른 확인이 VPN 을 켜고 1초 뒤 연결이 `reach ok` 길로 갔다. 이 경우에 데워야 한다. */
    @Test
    fun warmsWhenVpnJustTurnedOn() {
        val p = FakePort(reachable = true, vpnUp = true, sinceUp = 900L to "app", rtts = listOf(1_400, 610, 140, 120))
        val r = WgPath.ensure(p, connect())
        assertEquals(WgPath.Outcome.REACHABLE, r.outcome)
        val w = r.warm!!
        assertEquals("ok", w.result)
        assertEquals(listOf<Long?>(1_400, 610, 140, 120), w.samples)
        assertEquals(1_400 + 610 + 140 + 120 + 3 * Warmup.INTERVAL_MS, w.ms)
        assertTrue(p.logs.last(), p.logs.last().startsWith("Connect warmup result=ok ms=2870 samples=1400,610,140,120 reason=recent_up since_up_ms=900 by=app who=connect"))
    }

    @Test
    fun slowPathTimesOutButStillConnects() {
        val p = FakePort(reachable = true, vpnUp = true, sinceUp = 500L to "app", rtts = listOf(1_400))
        val r = WgPath.ensure(p, connect())
        assertEquals(WgPath.Outcome.REACHABLE, r.outcome)
        val w = r.warm!!
        assertEquals("timeout", w.result)
        assertEquals(Warmup.MAX_MS, w.ms)
        assertEquals(listOf<Long?>(1_400, 1_400), w.samples) // 1400+200+1400 = 3000
    }

    @Test
    fun failedProbesCountAsSlowAndTimeOut() {
        val p = FakePort(reachable = true, sinceUp = 0L to "other", rtts = listOf(5_000))
        val w = WgPath.ensure(p, connect()).warm!!
        assertEquals("timeout", w.result)
        assertEquals(Warmup.MAX_MS, w.ms)
        assertTrue(w.samples.all { it == null })
        assertTrue(w.describe().contains("samples=x,x"))
    }

    @Test
    fun oneFastSampleIsNotEnough() {
        val p = FakePort(reachable = true, sinceUp = 100L to "app", rtts = listOf(100, 400, 100, 100))
        val w = WgPath.ensure(p, connect()).warm!!
        assertEquals("ok", w.result)
        assertEquals(4, w.samples.size)
    }

    @Test
    fun skippedWhenVpnNotRecentlyUp() {
        val old = FakePort(reachable = true, sinceUp = 40_000L to "app")
        val w = WgPath.ensure(old, connect()).warm!!
        assertEquals("skipped", w.result)
        assertEquals("not_recent since_up_ms=40000", w.reason)
        assertEquals(0, old.probes())
        val never = FakePort(reachable = true)
        assertEquals("no_vpn_up_seen", WgPath.ensure(never, connect()).warm!!.reason)
        assertEquals(0, never.probes())
        assertTrue(never.logs.last().startsWith("Connect warmup result=skipped ms=0 samples=- reason=no_vpn_up_seen who=connect"))
    }

    @Test
    fun cancelledStopsWarming() {
        val p = FakePort(reachable = true, sinceUp = 0L to "app", rtts = listOf(1_000))
        var n = 0
        val w = WgPath.ensure(p, WgPath.Request("reconnect", WgPath.Purpose.VIEW, cancelled = { n++ >= 1 })).warm!!
        assertEquals("cancelled", w.result)
        assertEquals(1, w.samples.size)
    }

    @Test
    fun warmupRunAloneMatchesThresholds() {
        val p = FakePort(rtts = listOf(Warmup.FAST_MS, Warmup.FAST_MS))
        val w = Warmup.run(p, Warmup.RECENT_MS)
        assertEquals("ok", w.result) // 경계값(150ms, 15초)은 통과·데우기 대상
        assertFalse(Warmup.run(FakePort(), Warmup.RECENT_MS + 1).ran)
        assertNotNull(w.reason)
    }

    @Test
    fun warmingStageIsReported() {
        val p = FakePort(reachable = true, sinceUp = 100L to "app", rtts = listOf(60, 70))
        val stages = mutableListOf<WgPath.Stage>()
        WgPath.ensure(p, connect(stages))
        assertEquals(listOf(WgPath.Stage.WARMING), stages)
        assertEquals(listOf("reach", "probe", "probe"), p.events)
    }

    // ── 0.6.1: 거절은 VPN 이 켜져 있을 때만 닿음 ──
    /** 사내 Wi-Fi 같은 망이 VPN 없이 10.0.0.1 에 거절을 돌려줬다. VPN 꺼짐 + 거절 → 안 닿음. */
    @Test fun refusedWithVpnOffIsUnreachable() {
        val p = FakePort(refuse = true, vpnUp = false)
        val r = WgPath.ensure(p, reconnect())
        assertEquals(WgPath.Outcome.UNREACHABLE, r.outcome)
        assertEquals(listOf("reach"), p.events)
        assertTrue(p.logs.first(), p.logs.first().contains("result=fail") && p.logs.first().endsWith("refused=1 vpn_up=0"))
    }

    /** VPN 이 켜져 있는데 거절이면 중계기만 내려간 것: 닿음으로 본다(세션이 relay_down 으로 다시 붙는다). */
    @Test fun refusedWithVpnOnIsReachable() {
        val p = FakePort(refuse = true, vpnUp = true)
        val r = WgPath.ensure(p, reconnect())
        assertEquals(WgPath.Outcome.REACHABLE, r.outcome)
        assertTrue(p.logs.first(), p.logs.first().startsWith("Connect reach ok") && p.logs.first().endsWith("refused=1 vpn_up=1"))
    }

    /** 시간 초과는 VPN 이 켜져 있어도 안 닿음이다(칸은 붙지 않는다). */
    @Test fun timeoutIsUnreachableRegardlessOfVpn() {
        val p = FakePort(vpnUp = true)
        val r = WgPath.ensure(p, reconnect())
        assertEquals(WgPath.Outcome.UNREACHABLE, r.outcome)
        assertFalse(p.logs.first().contains("refused="))
    }

    @Test fun reachRule() {
        val refused = java.net.ConnectException("isConnected failed: ECONNREFUSED (Connection refused)")
        assertNull(ReachRule.effective(refused, vpnUp = true))
        assertEquals(refused, ReachRule.effective(refused, vpnUp = false))
        val t = SocketTimeoutException("t")
        assertEquals(t, ReachRule.effective(t, vpnUp = true))
        assertNull(ReachRule.effective(null, vpnUp = false))
        assertEquals("", ReachRule.fields(t, true))
    }
}
