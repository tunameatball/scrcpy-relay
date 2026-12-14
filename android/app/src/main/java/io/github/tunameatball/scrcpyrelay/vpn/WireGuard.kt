package io.github.tunameatball.scrcpyrelay.vpn

import android.content.Context
import android.os.SystemClock
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.log.VpnWatch
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 서버에 닿는지 보기와 VPN 이 올라온 때 기록(1.0.2 부터 VPN 은 앱의 내장 터널로만 켠다, WireGuard 앱에 부탁하지 않는다).
 * 판단 기준은 'VPN 이 켜져 있나' 가 아니라 '서버에 닿나' 다(다른 VPN 이 켜져 있을 수 있다).
 * 내장 터널 길([io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedPath])·VPN 감시([VpnWatch])·세션이 쓴다.
 */
object WireGuard {
    const val QUICK_CHECK_MS = 1_500

    /**
     * TCP 로 닿는지만 본다. 닿으면 null, 아니면 그 예외(거절도 그대로 낸다). 거절을 "길은 닿음" 으로 볼지는 VPN 이 켜져 있을 때만
     * [ReachRule] 이 정한다(0.6.1: 사내 Wi-Fi 처럼 VPN 없이도 10.0.0.1 에 거절을 돌려주는 망에서 0.6.0 이 터널을 켜지 않았다).
     */
    fun reach(host: String, port: Int, timeoutMs: Int = QUICK_CHECK_MS): Throwable? =
        runCatching { Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) } }.exceptionOrNull()

    /** 지금 VPN 이 켜져 있나: 내장 터널이 올라와 있거나 기본 망이 VPN(다른 앱의 VPN 포함). */
    fun vpnUp(context: Context): Boolean = io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedTunnel.isUp || VpnWatch.isUp(context)

    /**
     * VPN 이 올라온 때(elapsedRealtime). [markVpnUp] 는 내장 터널을 켜고 올라온 것을 본 때(앱이 켬), VpnWatch 는 기본 네트워크가
     * VPN 으로 바뀐 때(누가 켰든) 부른다. 길 데우기가 "막 올라왔나" 를 본다.
     */
    @Volatile private var appUpAt = 0L
    @Volatile private var anyUpAt = 0L
    fun markVpnUp(byApp: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (byApp) appUpAt = now
        anyUpAt = now
    }

    /** 올라온 지 지난 ms 와 누가(app|other). 앱이 [Warmup.RECENT_MS] 안에 켰으면 app. 로그에만 쓴다. */
    fun sinceVpnUp(): Pair<Long, String>? {
        val now = SystemClock.elapsedRealtime()
        val at = anyUpAt.takeIf { it > 0 } ?: return null
        val byApp = appUpAt > 0 && now - appUpAt <= Warmup.RECENT_MS
        return (now - at) to if (byApp) "app" else "other"
    }

    /** [WgPath.Port] 의 실제 구현. */
    fun port(context: Context, host: String, port: Int): WgPath.Port = object : WgPath.Port {
        override val target = "host=$host port=$port"
        override fun reach() = reach(host, port)
        override fun vpnUp() = vpnUp(context)
        override fun sinceVpnUp() = WireGuard.sinceVpnUp()
        override fun nowMs() = SystemClock.elapsedRealtime()
        override fun sleep(ms: Long) = Thread.sleep(ms)
        override fun probeMs(timeoutMs: Int): Long? {
            val t0 = SystemClock.elapsedRealtime()
            return if (reach(host, port, timeoutMs) == null) SystemClock.elapsedRealtime() - t0 else null
        }
        override fun log(tag: String, fields: String) = AppLog.i(tag, fields)
    }
}
