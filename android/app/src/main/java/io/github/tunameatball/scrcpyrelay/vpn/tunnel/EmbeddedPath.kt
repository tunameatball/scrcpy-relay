package io.github.tunameatball.scrcpyrelay.vpn.tunnel

import android.content.Context
import android.os.SystemClock
import io.github.tunameatball.scrcpyrelay.vpn.WgPath
import io.github.tunameatball.scrcpyrelay.vpn.WireGuard
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.log.VpnWatch

/**
 * 내장 설정이 있을 때 서버에 닿게 하는 길(0.3.0, 1.0.2 부터 VPN 을 켜는 유일한 길). [TunnelRoute] 로 정한다:
 * 닿으면 그대로(이미 켠 시스템 VPN 이면 external, VPN 없이 닿으면 direct), 다른 VPN 이 켜져 있는데 안 닿으면 바꿀지 묻게,
 * VPN 이 없으면 내장 터널을 켠다(동의가 없으면 묻게). 앱이 켠 것이 분명하니 누가 켰나 판단이 없다.
 */
object EmbeddedPath {
    private const val WAIT_AFTER_UP_MS = 8_000L

    /** 터널을 켜고 닿기를 보는 중(0.3.2): 중계기 상태 줄이 "VPN 켜는 중…" 을 보인다. */
    @Volatile var bringingUp = false; private set

    /** 켠 터널로 닿았다(0.3.2): 첫 화면이 중계기 상태를 다시 본다. 첫 화면이 보일 때만 건다. */
    @Volatile var onReady: (() -> Unit)? = null

    fun ensure(context: Context, host: String, port: Int, req: WgPath.Request): WgPath.Result {
        val view = req.purpose == WgPath.Purpose.VIEW
        val t0 = SystemClock.elapsedRealtime()
        // 시험용(디버그 빌드만): 바깥 길로도 닿는 에뮬레이터에서 내장 터널 길을 시험하려고 "안 닿음" 으로 본다.
        val force = forceEmbedded(context) && !EmbeddedTunnel.isUp
        val raw = if (force) java.net.SocketTimeoutException("debug_force_embedded") else WireGuard.reach(host, port)
        val reachMs = SystemClock.elapsedRealtime() - t0
        val ours = EmbeddedTunnel.isUp
        // 거절은 VPN 이 켜져 있을 때만 닿음(0.6.1, ReachRule): 꺼져 있으면 지금 망이 답한 것이라 터널을 켠다.
        val vpnUp = raw != null && !force && (ours || VpnWatch.isUp(context))
        val first = io.github.tunameatball.scrcpyrelay.vpn.ReachRule.effective(raw, vpnUp)
        val route = if (ours && first == null) TunnelRoute.Route.DIRECT
            else TunnelRoute.decide(systemVpnUp = VpnWatch.isUp(context) && !ours && !force, reachable = first == null)
        val routeName = if (ours && first == null) "embedded" else route.name.lowercase()
        if (view) AppLog.i("Connect", "reach ${if (first == null) "ok" else "fail"} $host:$port route=$routeName who=${req.who} ms=$reachMs " +
            "result=${if (first == null) "ok" else io.github.tunameatball.scrcpyrelay.log.Op.resultOf(first)}${io.github.tunameatball.scrcpyrelay.vpn.ReachRule.fields(raw, vpnUp)}")
        fun done(o: WgPath.Outcome, r: String) = WgPath.Result(o, firstError = first).also { it.route = r }
        return when (route) {
            TunnelRoute.Route.EXTERNAL -> done(WgPath.Outcome.REACHABLE, "external")
            TunnelRoute.Route.DIRECT -> done(WgPath.Outcome.REACHABLE, routeName)
            TunnelRoute.Route.ASK_SWITCH, TunnelRoute.Route.EMBEDDED -> {
                if (route == TunnelRoute.Route.ASK_SWITCH && !req.allowSwitch) return done(WgPath.Outcome.SWITCH_NEEDED, "embedded")
                if (EmbeddedTunnel.consentIntent(context) != null) return done(WgPath.Outcome.CONSENT_NEEDED, "embedded")
                req.onStage(WgPath.Stage.TURNING_ON)
                bringingUp = true
                try {
                    if (!EmbeddedTunnel.up(context, req.who)) return done(WgPath.Outcome.UNREACHABLE, "embedded")
                    WireGuard.markVpnUp(byApp = true)
                    val up = SystemClock.elapsedRealtime()
                    val r = fastReach(host, port, req.cancelled)
                    AppLog.i("Tunnel", "reach after_up ms=${SystemClock.elapsedRealtime() - up} tries=${r.tries} result=${if (r.ok) "ok" else "fail"} who=${req.who}")
                    done(if (r.ok) WgPath.Outcome.REACHABLE else WgPath.Outcome.UNREACHABLE, "embedded")
                } finally {
                    bringingUp = false
                    onReady?.invoke()
                }
            }
        }
    }

    /**
     * VPN 자동 켜기(1.0.2, [io.github.tunameatball.scrcpyrelay.vpn.VpnAuto]): 닿는지 보지 않고 켠다. 켜는 동안 중계기 상태 줄은 "VPN 켜는 중…",
     * 끝나면 첫 화면이 중계기 상태를 다시 본다([onReady]). 허용·다른 VPN 은 부르는 쪽이 먼저 걸렀다.
     */
    fun autoUp(context: Context, why: String): Boolean {
        bringingUp = true
        try {
            val ok = EmbeddedTunnel.up(context, why)
            if (ok) WireGuard.markVpnUp(byApp = true)
            return ok
        } finally {
            bringingUp = false
            onReady?.invoke()
        }
    }

    /** 디버그 빌드이고 앱 전용 바깥 폴더(files/)에 debug_force_embedded 파일이 있으면 true. 릴리스 빌드는 늘 false. */
    private fun forceEmbedded(c: Context): Boolean =
        c.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
            java.io.File(c.getExternalFilesDir(null), "debug_force_embedded").exists()

    /**
     * 막 켠 터널로 닿는지 짧게 자주 본다(0.3.2, [io.github.tunameatball.scrcpyrelay.vpn.ReachProbe]). 소켓은 VPN 망([VpnWatch.vpnNetwork])에서 만든다:
     * 터널이 막 올라온 순간 만든 소켓이 아직 기존 망으로 나가는 것을 막으려고. 망을 아직 모르면 기본 소켓.
     * 시도마다 `Tunnel reach_try n= ms= result= net=vpn|default`.
     */
    private fun fastReach(host: String, port: Int, cancelled: () -> Boolean): io.github.tunameatball.scrcpyrelay.vpn.ReachProbe.Result {
        val probe = io.github.tunameatball.scrcpyrelay.vpn.ReachProbe(now = { SystemClock.elapsedRealtime() }, sleep = { Thread.sleep(it) })
        var net = "default"
        return probe.run(WAIT_AFTER_UP_MS, cancelled, connect = { timeout ->
            val vpn = VpnWatch.vpnNetwork
            net = if (vpn != null) "vpn" else "default"
            runCatching {
                (vpn?.socketFactory?.createSocket() ?: java.net.Socket()).use { it.connect(java.net.InetSocketAddress(host, port), timeout) }
            }.exceptionOrNull()?.javaClass?.simpleName
        }, onTry = { n, ms, result -> AppLog.i("Tunnel", "reach_try n=$n ms=$ms result=$result net=$net") })
    }
}
