package io.github.tunameatball.scrcpyrelay.log

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * VPN 이 켜졌다·꺼졌다를 프로세스가 사는 동안(시작 화면 포함) 그 순간 남긴다(실기기 로그: 세션 사이에 WireGuard 가 꺼진 기록이 없었다).
 * 기본 네트워크에 TRANSPORT_VPN 이 있는지로 본다. 권한 없음(ACCESS_NETWORK_STATE).
 */
object VpnWatch {
    @Volatile private var lastUp: Boolean? = null
    private var started = false
    /** 지금 올라와 있는 VPN 망(내장 터널은 이 앱만 지나가므로 우리 것). 막 켠 터널로 닿는지 볼 때 이 망의 소켓을 쓴다(0.3.2). */
    @Volatile var vpnNetwork: Network? = null; private set

    /** VPN 망 요청(VPN 이 아닌 망 조건을 뺀다). */
    fun vpnRequest(): android.net.NetworkRequest = android.net.NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()

    fun start(context: Context) {
        if (started) return
        started = true
        val cm = context.getSystemService(ConnectivityManager::class.java)
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN), "default_changed")
                override fun onLost(network: Network) = update(false, "default_lost")
            })
        }.onFailure { AppLog.caught("vpn_watch", it) }
        runCatching {
            cm.registerNetworkCallback(vpnRequest(), object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { vpnNetwork = network }
                override fun onLost(network: Network) { if (vpnNetwork == network) vpnNetwork = null }
            })
        }.onFailure { AppLog.caught("vpn_watch_net", it) }
    }

    @Synchronized private fun update(up: Boolean, why: String) {
        if (up == lastUp) return
        val before = lastUp
        lastUp = up
        // 처음 콜백은 기준값만 잡는다(시작 상태는 logState 가 남긴다).
        if (before == null) return
        AppLog.i("Vpn", "${if (up) "up" else "down"} why=$why")
        if (up) io.github.tunameatball.scrcpyrelay.vpn.WireGuard.markVpnUp(byApp = false)
    }

    /** 지금 기본 네트워크가 VPN 인지. */
    fun isUp(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        return runCatching { cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ?: false }.getOrDefault(false)
    }

    /** 지금 VPN 이 기본 네트워크인지 한 줄(앱 시작·시작 화면 onResume). */
    fun logState(context: Context, where: String) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        AppLog.i("Vpn", "state where=$where up=${caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ?: false} " +
            "iface=${cm.activeNetwork?.let { cm.getLinkProperties(it)?.interfaceName } ?: "-"}")
    }
}
