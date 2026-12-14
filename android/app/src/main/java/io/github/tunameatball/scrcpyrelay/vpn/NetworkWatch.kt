package io.github.tunameatball.scrcpyrelay.vpn

import io.github.tunameatball.scrcpyrelay.quietly
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

/**
 * 첫 화면이 보이는 동안 네트워크 바뀜을 받는다(0.3.2): 기본 망(와이파이↔LTE, VALIDATED)과 VPN 망(올라옴·내려감).
 * 받은 것은 [onChange] 로 이유 한 단어만 넘긴다(디바운스는 [NetChangeDebouncer]). 신호 세기만 바뀐 onCapabilitiesChanged 는 거른다.
 */
class NetworkWatch(private val ctx: Context, private val onChange: (String) -> Unit) {
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val seen = HashMap<Network, Pair<String, Boolean>>()
    private var defaultCb: ConnectivityManager.NetworkCallback? = null
    private var vpnCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var baseline = true
    @Volatile private var startedNs = 0L

    private fun kind(c: NetworkCapabilities) = when {
        c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
        c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
        else -> "other"
    }

    fun start() {
        stop() // 두 번 등록되지 않게(onResume·onPause 짝이 어긋나도)
        baseline = true
        startedNs = System.nanoTime()
        defaultCb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
                val now = kind(c) to c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val before = synchronized(seen) { seen.put(n, now) }
                // 등록하자마자 오는 지금 망 알림은 기준값만 잡는다(보일 때마다 헛확인하지 않게).
                if (baseline) { baseline = false; return }
                if (before == null) onChange("default_${now.first}")
                else if (before.first != now.first) onChange("default_${now.first}")
                else if (!before.second && now.second) onChange("validated")
            }
            override fun onLost(n: Network) { synchronized(seen) { seen.remove(n) }; onChange("default_lost") }
        }
        vpnCb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { if (System.nanoTime() - startedNs > 300_000_000L) onChange("vpn_available") }
            override fun onLost(n: Network) = onChange("vpn_lost")
        }
        runCatching {
            cm.registerDefaultNetworkCallback(defaultCb!!)
            cm.registerNetworkCallback(io.github.tunameatball.scrcpyrelay.log.VpnWatch.vpnRequest(), vpnCb!!)
        }.onFailure { io.github.tunameatball.scrcpyrelay.log.AppLog.caught("network_watch", it) }
    }

    fun stop() {
        defaultCb?.let { quietly { cm.unregisterNetworkCallback(it) } }
        vpnCb?.let { quietly { cm.unregisterNetworkCallback(it) } }
        defaultCb = null; vpnCb = null
        synchronized(seen) { seen.clear() }
    }
}
