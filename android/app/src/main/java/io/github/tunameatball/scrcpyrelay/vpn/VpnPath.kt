package io.github.tunameatball.scrcpyrelay.vpn

import android.content.Context
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedPath
import io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedTunnel
import io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelKeeper
import io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelLifecycle
import io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelStore

/**
 * 서버에 닿는 길의 입구 하나(0.3.1). 화면·통계는 이것만 부르고 WireGuard·WgPath·tunnel 을 직접 부르지 않는다.
 * 길은 둘이다(README 구조 절): 이미 켠 시스템 VPN 그대로(external), 내장 터널(embedded, 설정이 있을 때).
 * 1.0.2 부터 WireGuard 앱에 켜 달라고 부탁하는 길은 없다(VPN 자동 켜기가 꺼져 있으면 닿는지만 본다).
 */
object VpnPath {
    /** 내장 터널을 켜고 닿기를 보는 중(0.3.2). */
    val bringingUp: Boolean get() = EmbeddedPath.bringingUp

    /** 켠 터널로 닿았을 때 부를 것(첫 화면이 보일 때만 건다). */
    fun onTunnelReady(f: (() -> Unit)?) { EmbeddedPath.onReady = f }

    /**
     * 연결·다시 연결: 닿게 한다. VPN 자동 켜기([VpnAuto], 1.0.2)가 켜져 있으면 앱의 터널을 켜서라도(지금처럼),
     * 꺼져 있으면 닿는지만 본다(앱이 VPN 을 켜지 않는다, WireGuard 앱에 부탁하지도 않는다). 안 닿으면 route=auto_off.
     */
    fun ensure(ctx: Context, host: String, port: Int, req: WgPath.Request): WgPath.Result =
        // 자동 켜기가 켜져 있으면 내장 설정이 있다([VpnAuto.isOn]).
        if (VpnAuto.isOn(ctx)) EmbeddedPath.ensure(ctx, host, port, req) else reachOnly(ctx, host, port, req)

    /** 자동 켜기 꺼짐: 켜지 않고 닿는지만 본다(닿으면 보기용은 길 데우기까지, [WgPath.ensure]). */
    private fun reachOnly(ctx: Context, host: String, port: Int, req: WgPath.Request): WgPath.Result {
        val r = WgPath.ensure(WireGuard.port(ctx, host, port), req)
        if (!r.reachable) {
            r.route = AUTO_OFF
            if (req.purpose == WgPath.Purpose.VIEW) AppLog.i("Connect", "vpn_auto off vpn_up=${io.github.tunameatball.scrcpyrelay.log.VpnWatch.isUp(ctx)} " +
                "has_config=${TunnelStore.has(ctx)} who=${req.who} action=none")
        }
        return r
    }

    /** [WgPath.Result.route]: 자동 켜기가 꺼져 있어 켜지 않았고 닿지 않았다. 화면은 "VPN 이 꺼져 있어요" + [설정 열기]. */
    const val AUTO_OFF = "auto_off"

    /** 내장 터널 수명 사건(앞·뒤·보기 시작·끝). */
    fun lifecycle(event: TunnelLifecycle.Event) = TunnelKeeper.on(event)

    /**
     * 앱 끝(뒤로): 내장 터널은 바로 끈다. 그리고 배경에서 올리는 중이면 최대 1초 기다리고 세션 밖 adb 를 닫는다.
     * 사용자가 켰거나 다른 앱이 켠 VPN 은 건드리지 않는다.
     */
    fun exitCleanup() {
        TunnelKeeper.on(TunnelLifecycle.Event.BACK_EXIT)
        Thread({ io.github.tunameatball.scrcpyrelay.log.Op.run("App", "exit_cleanup") { exitCleanupBody() } }, "app-exit").start()
    }

    private fun exitCleanupBody() {
        val adbLeft = io.github.tunameatball.scrcpyrelay.log.LogSync.closeForExit(1_000)
        AppLog.i("Vpn", "exit_cleanup adb_open_n=$adbLeft")
        AppLog.flush()
    }

    /** 세션 요약의 `tunnel=`(0.3.0): embedded(내장, 바이트 포함)·external(다른 VPN)·none. */
    fun summaryField(ctx: Context, base: Triple<Long, Long, Long>?): String {
        EmbeddedTunnel.stats(ctx)?.let { s ->
            return "tunnel=embedded tunnel_rx=${s.first - (base?.first ?: 0)} tunnel_tx=${s.second - (base?.second ?: 0)}"
        }
        return "tunnel=" + if (io.github.tunameatball.scrcpyrelay.log.VpnWatch.isUp(ctx)) "external" else "none"
    }

    /** 보기 시작 때 내장 터널 바이트 기준. */
    fun statsBase(ctx: Context): Triple<Long, Long, Long>? = EmbeddedTunnel.stats(ctx)
}
