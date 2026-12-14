package io.github.tunameatball.scrcpyrelay.log

import io.github.tunameatball.scrcpyrelay.quietly
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.TelephonyManager

/**
 * 네트워크·기기 상태를 바뀔 때와 30초마다 남긴다(영상 화면이 보이는 동안만).
 * - net: 전송 방식(wifi/cellular/vpn…), Wi-Fi 주파수·RSSI·링크 속도, 셀룰러 종류(LTE/NR)·레벨·dBm, VPN 여부.
 * - dev: 배터리 온도, 열 상태(PowerManager.getCurrentThermalStatus).
 * 권한은 ACCESS_NETWORK_STATE 만 쓴다(Wi-Fi 정보는 NetworkCapabilities.transportInfo 로 읽는다). SSID/BSSID·IP·위치는 남기지 않는다.
 * 셀룰러 정보는 TelephonyManager.getSignalStrength() 로만 얻는다(권한 없이). 실패하면 `cell=-`.
 */
class DeviceMonitor(private val context: Context) {
    companion object {
        /** 마지막으로 본 네트워크 요약(Stall 줄에 붙인다). */
        @Volatile var brief: String = "transport=-"
        /** 마지막 Wi-Fi RSSI·셀룰러 dBm(세션 요약의 평균·최솟값). 없으면 null. */
        @Volatile var lastRssi: Int? = null
        @Volatile var lastDbm: Int? = null

        /**
         * 연결 실패 줄(`Connect fail`)에 붙일 망 상태 한 번: `transport= vpn= rssi= cell= level= dbm=`(없는 칸은 뺀다).
         * DeviceMonitor 는 보기 화면에서만 돌아 첫 화면 실패 때는 망 줄이 없었다. 부르는 스레드에서 바로 읽는다(실패 때 한 번).
         */
        fun connectFailFields(context: Context): String = runCatching { pickFields(DeviceMonitor(context).netState(), FAIL_KEYS) }
            .getOrElse { "transport=- net_err=${it.javaClass.simpleName}" }

        private val FAIL_KEYS = listOf("transport", "vpn", "rssi", "cell", "level", "dbm")

        /** `k=v …` 글에서 [keys] 칸만 그 차례로(없는 칸은 뺀다). */
        fun pickFields(s: String, keys: List<String>): String {
            val kv = s.split(" ").mapNotNull { it.split("=", limit = 2).takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()
            return keys.mapNotNull { k -> kv[k]?.let { "$k=$it" } }.joinToString(" ").ifEmpty { "transport=-" }
        }

        /**
         * 이 앱의 메모리·GC·스레드(Dev 줄 끝): `heap_used_mb= heap_max_mb= native_mb= gc_n= gc_ms= gc_blocking_n= gc_blocking_ms= threads=`.
         * gc_* 는 프로세스 시작부터의 누계(ART runtime stat), 차는 두 줄을 빼서 본다. 싸다(파일 하나·숫자 몇 개).
         */
        fun memFields(): String {
            val rt = Runtime.getRuntime()
            fun stat(k: String) = android.os.Debug.getRuntimeStat(k) ?: "-"
            return "heap_used_mb=${(rt.totalMemory() - rt.freeMemory()) / 1048576} heap_max_mb=${rt.maxMemory() / 1048576} " +
                "native_mb=${android.os.Debug.getNativeHeapAllocatedSize() / 1048576} gc_n=${stat("art.gc.gc-count")} gc_ms=${stat("art.gc.gc-time")} " +
                "gc_blocking_n=${stat("art.gc.blocking-gc-count")} gc_blocking_ms=${stat("art.gc.blocking-gc-time")} threads=${threadCount()}"
        }

        /** /proc/self/status 의 Threads: (없으면 -). */
        private fun threadCount(): String = runCatching {
            java.io.File("/proc/self/status").useLines { l -> l.firstOrNull { it.startsWith("Threads:") }?.substringAfter(':')?.trim() }
        }.getOrNull() ?: "-"
    }

    /**
     * 밑바탕 Wi-Fi 네트워크(TRANSPORT_WIFI)를 따로 듣는다. VPN 이 기본 네트워크면 그 caps 엔 WifiInfo 가 없어서
     * (실기기 로그: transport=wifi+vpn 에 Wi-Fi 값이 하나도 없었다). SSID/BSSID 는 남기지 않는다.
     */
    @Volatile private var wifiCaps: NetworkCapabilities? = null
    private var lastBand: String? = null
    private var lastMhz: Int? = null
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            wifiCaps = caps
            val w = if (Build.VERSION.SDK_INT >= 31) caps.transportInfo as? WifiInfo else null
            if (w != null && w.frequency > 0) {
                val band = bandOf(w.frequency)
                if (lastMhz != null && (band != lastBand || w.frequency != lastMhz)) {
                    AppLog.i("Wifi", "change band_from=$lastBand band_to=$band mhz_from=$lastMhz mhz_to=${w.frequency} rssi=${w.rssi} " +
                        "kind=${if (band != lastBand) "band" else "channel_or_roam"}")
                }
                lastBand = band
                lastMhz = w.frequency
            }
        }
        override fun onLost(network: Network) {
            wifiCaps = null
            AppLog.i("Wifi", "lost")
            lastBand = null; lastMhz = null
        }
    }

    private fun bandOf(mhz: Int) = when { mhz < 3000 -> "2.4"; mhz < 5925 -> "5"; else -> "6" }

    private fun wifiStandard(w: WifiInfo): String = when (w.wifiStandard) {
        1 -> "legacy"; 4 -> "11n"; 5 -> "11ac"; 6 -> "11ax"; 7 -> "11ad"; 8 -> "11be"; else -> "?"
    }

    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val pm = context.getSystemService(PowerManager::class.java)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var lastNet: String? = null
    private var lastDev: String? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { handler?.post { logNet(force = false) } }
        override fun onLost(network: Network) { handler?.post { logNet(force = false) } }
    }
    /** 모든 네트워크의 콜백(Wi-Fi↔셀룰러 전환, VPN 켜짐·꺼짐)을 그 순간 남긴다. */
    private val allCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { AppLog.i("Net", "cb=onAvailable ${transportsOf(network)}") }
        override fun onLost(network: Network) { AppLog.i("Net", "cb=onLost net_id=${network.hashCode()}") }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val t = transports(caps)
            val key = "${network.hashCode()}:$t:${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}"
            if (key != lastCapsKey[network.hashCode()]) {
                lastCapsKey[network.hashCode()] = key
                AppLog.i("Net", "cb=onCapabilitiesChanged net_id=${network.hashCode()} transport=$t validated=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}")
            }
        }
    }
    private val lastCapsKey = java.util.concurrent.ConcurrentHashMap<Int, String>()

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            AppLog.i("Screen", if (i.action == Intent.ACTION_SCREEN_ON) "on" else "off")
        }
    }
    private var pssAt = 0L
    @Volatile private var lastHeadroom: Float? = null

    private fun transportsOf(n: Network) = cm.getNetworkCapabilities(n)?.let { "net_id=${n.hashCode()} transport=${transports(it)}" } ?: "net_id=${n.hashCode()}"

    private fun transports(caps: NetworkCapabilities) = buildList {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
    }.joinToString("+").ifEmpty { "other" }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { st ->
        val h = runCatching { pm.getThermalHeadroom(10) }.getOrNull()?.takeIf { !it.isNaN() }?.also { lastHeadroom = it }
        AppLog.i("Thermal", "status=$st headroom_10s=${h?.let { "%.2f".format(it) } ?: lastHeadroom?.let { "%.2f(prev)".format(it) } ?: "-"}")
        handler?.post { logDev(force = false) }
    }
    /** 볼륨·벨소리 모드·출력 장치가 바뀌면 Dev change 를 바로 남긴다(30초를 기다리지 않게). */
    private val soundReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { handler?.post { logDev(force = false) } }
    }
    private val deviceCallback = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>?) { handler?.post { logDev(force = false) } }
        override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>?) { handler?.post { logDev(force = false) } }
    }

    private val tick = object : Runnable {
        override fun run() {
            logNet(force = true)
            logDev(force = true)
            handler?.postDelayed(this, 30_000)
        }
    }

    fun start() {
        if (thread != null) return
        val t = HandlerThread("device-monitor").apply { start() }
        thread = t
        handler = Handler(t.looper)
        runCatching { cm.registerDefaultNetworkCallback(callback, handler!!) }.onFailure { AppLog.caught("net_default_callback", it) }
        runCatching {
            val req = android.net.NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            cm.registerNetworkCallback(req, allCallback, handler!!)
        }.onFailure { AppLog.caught("net_all_callback", it) }
        runCatching {
            val req = android.net.NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
            cm.registerNetworkCallback(req, wifiCallback, handler!!)
        }.onFailure { AppLog.caught("wifi_callback", it) }
        runCatching {
            context.registerReceiver(screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
            })
        }.onFailure { AppLog.caught("screen_receiver", it) }
        quietly { pm.addThermalStatusListener(context.mainExecutor, thermalListener) }
        runCatching {
            // VOLUME_CHANGED_ACTION 은 숨은 이름이지만 앱이 동적으로 받을 수 있다(권한 없음).
            context.registerReceiver(soundReceiver, IntentFilter().apply {
                addAction("android.media.VOLUME_CHANGED_ACTION")
                addAction(android.media.AudioManager.RINGER_MODE_CHANGED_ACTION)
            }, Context.RECEIVER_NOT_EXPORTED)
            context.getSystemService(android.media.AudioManager::class.java).registerAudioDeviceCallback(deviceCallback, handler)
        }.onFailure { AppLog.caught("sound_receiver", it) }
        handler!!.post(tick)
    }

    fun stop() {
        quietly { cm.unregisterNetworkCallback(callback) }
        quietly { cm.unregisterNetworkCallback(allCallback) }
        quietly { cm.unregisterNetworkCallback(wifiCallback) }
        wifiCaps = null
        quietly { context.unregisterReceiver(screenReceiver) }
        lastCapsKey.clear()
        quietly { pm.removeThermalStatusListener(thermalListener) }
        quietly { context.unregisterReceiver(soundReceiver) }
        quietly { context.getSystemService(android.media.AudioManager::class.java).unregisterAudioDeviceCallback(deviceCallback) }
        handler?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread = null
        handler = null
        lastNet = null
        lastDev = null
    }

    private fun logNet(force: Boolean) {
        val s = runCatching { netState() }.getOrElse { AppLog.caught("net_state", it); "net=오류:${it.javaClass.simpleName}" }
        brief = briefOf(s)
        // 바뀜 판단: transport·vpn·iface·신호 단계·Wi-Fi 대역만. 대역폭 추정(down/up_kbps)·rssi 숫자 흔들림은 넣지 않는다(3초마다 Net change 잡음).
        val key = changeKey(s)
        if (force || key != lastNet) {
            lastNet = key
            AppLog.i("Net", (if (force) "every30s " else "change ") + s)
        }
    }

    private fun logDev(force: Boolean) {
        val s = runCatching { devState() }.getOrElse { AppLog.caught("dev_state", it); "dev=오류:${it.javaClass.simpleName}" }
        // app_pss_kb 는 5분마다만 붙으므로 바뀜 판단에서 뺀다.
        // thermal_headroom_10s 는 잘게 계속 바뀌어 바뀜 판단에서 뺀다(30초 줄과 Thermal 줄에 남는다).
        // 메모리 칸은 늘 바뀌어 바뀜 판단에서 뺀다(30초 줄에 남는다).
        val key = s.substringBefore(" heap_used_mb=").substringBefore(" app_pss_kb=").replace(Regex(" thermal_headroom_10s=\\S+"), "")
        if (force || key != lastDev) {
            lastDev = key
            AppLog.i("Dev", (if (force) "every30s " else "change ") + s)
        }
    }

    private fun changeKey(s: String): String {
        val kv = s.split(" ").mapNotNull { it.split("=", limit = 2).takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()
        val rssiLevel = kv["rssi"]?.toIntOrNull()?.let { r -> when { r >= -55 -> 4; r >= -67 -> 3; r >= -75 -> 2; r >= -85 -> 1; else -> 0 } }
        return listOf("transport", "vpn", "iface", "band", "level", "cell").joinToString(" ") { "$it=${kv[it]}" } + " rssi_level=$rssiLevel"
    }

    /** Stall 줄에 붙일 짧은 네트워크 상태: transport 와 rssi 또는 dbm, vpn. */
    private fun briefOf(s: String): String {
        val kv = s.split(" ").mapNotNull { it.split("=", limit = 2).takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()
        return buildList {
            add("transport=${kv["transport"] ?: "-"}")
            kv["rssi"]?.let { add("rssi=$it") }
            kv["dbm"]?.let { add("dbm=$it") }
            kv["vpn"]?.let { add("vpn=$it") }
        }.joinToString(" ")
    }

    @Suppress("DEPRECATION")
    internal fun netState(): String {
        val active = cm.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        if (caps == null) return "transport=none"
        val transports = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
        }
        val sb = StringBuilder("transport=${transports.joinToString("+").ifEmpty { "other" }}")
        sb.append(" vpn=${caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)}")
        // VPN 이 기본이면 Wi-Fi 정보는 밑바탕 Wi-Fi 네트워크에서 찾는다.
        val wifiCapsActive = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) caps
        else cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }.firstOrNull { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
        // 밑바탕 Wi-Fi 콜백에서 받은 것을 먼저 쓴다(VPN 아래에서도 보이게).
        val wcaps = this.wifiCaps ?: wifiCapsActive
        val wifi = if (Build.VERSION.SDK_INT >= 31) wcaps?.transportInfo as? WifiInfo else null
        lastRssi = wifi?.rssi
        if (wifi != null) {
            sb.append(" wifi_mhz=${wifi.frequency} band=${bandOf(wifi.frequency)} rssi=${wifi.rssi} link_mbps=${wifi.linkSpeed} tx_mbps=${wifi.txLinkSpeedMbps} " +
                "rx_mbps=${wifi.rxLinkSpeedMbps} std=${wifiStandard(wifi)} wifi_validated=${wcaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} " +
                "wifi_signal=${wcaps?.signalStrength}")
        }
        val cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }.any { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }
        if (cellular) sb.append(" ").append(cellState())
        sb.append(" down_kbps=${caps.linkDownstreamBandwidthKbps} up_kbps=${caps.linkUpstreamBandwidthKbps}")
        sb.append(" ").append(pathState(active))
        return sb.toString()
    }

    /** 기본 네트워크의 인터페이스 이름(tun0·wlan0·rmnet…). VPN 여부는 같은 줄의 vpn= 이 보인다. DNS 서버는 남기지 않는다. */
    private fun pathState(active: Network): String = "iface=${cm.getLinkProperties(active)?.interfaceName ?: "-"}"

    /**
     * 셀룰러: TelephonyManager.getSignalStrength() 만 쓴다(권한 없음). 있는 신호 종류 목록(예 LTE+NR = NSA 로 짐작),
     * LTE 의 rsrp/rsrq/rssnr, NR 의 ss_rsrp/ss_rsrq/ss_sinr. 실제 NR 상태(ServiceState)는 READ_PHONE_STATE 가 필요해 뺐다.
     */
    private fun cellState(): String = runCatching {
        val tm = context.getSystemService(TelephonyManager::class.java)
        val ss = tm.signalStrength ?: return "cell=-"
        val list = ss.cellSignalStrengths
        if (list.isEmpty()) return "cell=- level=${ss.level}"
        val types = list.joinToString("+") {
            when (it) { is CellSignalStrengthNr -> "NR"; is CellSignalStrengthLte -> "LTE"; else -> it.javaClass.simpleName.removePrefix("CellSignalStrength") }
        }
        val first = list.first()
        lastDbm = first.dbm.takeIf { it != Int.MAX_VALUE }
        val sb = StringBuilder("cell=$types level=${first.level} dbm=${first.dbm}")
        list.filterIsInstance<CellSignalStrengthLte>().firstOrNull()?.let {
            sb.append(" lte_rsrp=${v(it.rsrp)} lte_rsrq=${v(it.rsrq)} lte_rssnr=${v(it.rssnr)}")
        }
        list.filterIsInstance<CellSignalStrengthNr>().firstOrNull()?.let {
            sb.append(" nr_ss_rsrp=${v(it.ssRsrp)} nr_ss_rsrq=${v(it.ssRsrq)} nr_ss_sinr=${v(it.ssSinr)}")
        }
        sb.toString()
    }.getOrElse { AppLog.caught("cell_state", it); "cell=-" }

    /** CellInfo.UNAVAILABLE(Int.MAX_VALUE) 는 "-" 로. */
    private fun v(x: Int) = if (x == Int.MAX_VALUE) "-" else x.toString()

    private fun devState(): String {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }
        val thermal = when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "none"
            PowerManager.THERMAL_STATUS_LIGHT -> "light"
            PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "severe"
            PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
            else -> "?"
        }
        val bm = context.getSystemService(BatteryManager::class.java)
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        val mem = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val bucket = runCatching { context.getSystemService(android.app.usage.UsageStatsManager::class.java).appStandbyBucket }.getOrDefault(-1)
        val dataSaver = when (cm.restrictBackgroundStatus) {
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> "on"
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED -> "on_exempt"
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED -> "off"
            else -> "?"
        }
        // 1초 안에 다시 부르면 NaN 이 온다(Thermal 줄과 겹칠 때). 그땐 지난 값을 쓴다.
        val headroom = runCatching { pm.getThermalHeadroom(10) }.getOrNull()?.takeIf { !it.isNaN() }?.also { lastHeadroom = it } ?: lastHeadroom
        val sb = StringBuilder("battery_c=${temp?.let { "%.1f".format(it / 10.0) } ?: "-"} thermal=$thermal thermal_headroom_10s=${headroom?.let { "%.2f".format(it) } ?: "-"}")
        sb.append(" battery_pct=${bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)} charging=$charging")
        sb.append(" power_save=${pm.isPowerSaveMode} doze=${pm.isDeviceIdleMode} standby_bucket=$bucket data_saver=$dataSaver")
        sb.append(" avail_mem_mb=${mem.availMem / 1048576} low_memory=${mem.lowMemory}")
        sb.append(" ").append(runCatching { SoundState.current(context) }.getOrElse { "sound=오류:${it.javaClass.simpleName}" })
        sb.append(" ").append(runCatching { memFields() }.getOrElse { "heap_used_mb=- mem_err=${it.javaClass.simpleName}" })
        // 5분마다 이 앱의 PSS(비싸서 자주 재지 않는다). 한 번 재서 PSS 와 나눔(java·native·graphics·code, KB)을 함께.
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - pssAt >= 300_000) {
            pssAt = now
            val mi = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
            fun stat(k: String) = mi.getMemoryStat(k) ?: "-"
            sb.append(" app_pss_kb=${mi.totalPss} mem_java_kb=${stat("summary.java-heap")} mem_native_kb=${stat("summary.native-heap")} " +
                "mem_graphics_kb=${stat("summary.graphics")} mem_code_kb=${stat("summary.code")} mem_stack_kb=${stat("summary.stack")} " +
                "mem_swap_kb=${stat("summary.total-swap")}")
        }
        return sb.toString()
    }
}
