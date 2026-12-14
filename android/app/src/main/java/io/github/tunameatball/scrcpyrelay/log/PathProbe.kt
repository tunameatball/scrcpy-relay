package io.github.tunameatball.scrcpyrelay.log

import io.github.tunameatball.scrcpyrelay.quietly
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** 핑 한 묶음의 결과. [sent] 가 0 이면 핑을 돌리지 못한 것([error]). */
data class PingResult(val sent: Int, val received: Int, val avgMs: Double?, val maxMs: Double?, val error: String? = null, val dup: Int = 0) {
    val lossPct: Int get() = if (sent == 0) 100 else ((sent - received) * 100 + sent / 2) / sent
    fun describe(): String = when {
        error != null -> "err=$error"
        received == 0 -> "${lossPct}% -/-"
        else -> "${lossPct}% ${fmt(avgMs)}/${fmt(maxMs)}"
    } + if (dup > 0) " dup=$dup" else ""
    private fun fmt(v: Double?) = v?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "-"
}

/** /system/bin/ping 출력 읽기. 안드로이드와 떨어져 있어 단위 시험으로 본다. */
object PingParse {
    private val summary = Regex("""(\d+) packets transmitted, (\d+) (?:packets )?received""")
    private val dupRe = Regex("""\+(\d+) duplicates""")
    private const val MAX_SANE_MS = 60_000.0
    private val rtt = Regex("""(?:rtt|round-trip) min/avg/max(?:/mdev|/stddev)? = ([\d.]+)/([\d.]+)/([\d.]+)""")

    fun parse(out: String, exit: Int): PingResult {
        val s = summary.find(out) ?: return PingResult(0, 0, null, null, error = errorWord(out, exit))
        val r = rtt.find(out)
        // 말이 안 되는 시간(에뮬레이터 ICMP 흉내가 엉뚱한 답을 줄 때 10^15ms 가 나왔다)은 버린다.
        fun sane(v: String?) = v?.toDoubleOrNull()?.takeIf { it in 0.0..MAX_SANE_MS }
        val avg = sane(r?.groupValues?.get(2))
        val max = sane(r?.groupValues?.get(3))
        return PingResult(s.groupValues[1].toInt(), s.groupValues[2].toInt(), avg, if (avg == null) null else max,
            dup = dupRe.find(out)?.groupValues?.get(1)?.toInt() ?: 0)
    }

    /** 요약이 없을 때 까닭 한 낱말(주소·망 이름은 넣지 않는다). */
    fun errorWord(out: String, exit: Int): String {
        val o = out.lowercase()
        return when {
            "permission denied" in o || "operation not permitted" in o -> "not_permitted"
            "so_bindtodevice" in o -> "bind_failed"
            "network is unreachable" in o -> "net_unreachable"
            "unknown host" in o -> "unknown_host"
            else -> "exit_$exit"
        }
    }
}

/**
 * 연결 중 폰 쪽 구간별 핑(0.1.20). 영상 화면이 앞에 있는 동안 5초 남짓마다 세 곳을 동시에 핑해 한 줄:
 * `Path gw=lan 0% 3.1/9.8 inet=1.1.1.1 4% 12.0/30.1 path_inet=wifi srv=10.0.0.1 8% 15.2/40.3 transport=wifi+vpn`.
 * - gw: 밑단 망이 Wi-Fi·유선일 때의 기본 게이트웨이(셀룰러면 none, 0.1.21). 주소는 남기지 않는다(LogRedact: IP 는 남기지 않는다). 있으면 `lan`, 없으면 `none`,
 *   망·게이트웨이가 바뀌면 그 줄에 `gw_changed=true`.
 * - inet: 1.1.1.1. VPN 경로표가 1.1.1.1 을 품지 않으면(나눈 터널) 그대로 밑단 망으로 ICMP(path_inet=wifi|cell).
 *   품으면(전체 터널) 밑단 망에 묶은 UDP DNS 질의로 잰다(path_inet=wifi_udp53). 묶기가 막히면(우회 안 되는 VPN) 재지 않고
 *   path_inet=vpn_no_bypass, 다음부터는 터널로 ICMP(path_inet=vpn).
 * - gw 도 VPN 경로표가 품으면 터널로 가 엉뚱한(VPN 너머) 쪽을 재므로 재지 않는다: gw=lan not_measured_vpn_routed.
 * - srv: 접속 중인 중계기. Stats 의 rtt_ms(중계기 PING)와 별개인 ICMP.
 * 읽는 법: gw 손실 → 무선·그 망 안. gw 0 인데 inet 손실 → 그 망의 인터넷 출입구. 둘 다 0 인데 srv 손실 → 서버 쪽·터널.
 * ping 은 -c 25 -i 0.2 -W 1(권한 없는 최소 간격 0.2초), 셋을 동시에 돌린다.
 */
class PathProbe(private val context: Context, private val srvHost: String) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val procs = java.util.Collections.synchronizedSet(mutableSetOf<Process>())
    private var lastGwKey: String? = null

    fun start() {
        if (running) return
        // 진단 로그 보내기(LogSync, 기본 끔)를 켠 때만 잰다. 새로 깐 앱은 게이트웨이·1.1.1.1(제3자)·중계기 어디에도 핑을 보내지 않는다.
        if (!LogSync.isEnabled(context)) { AppLog.i("Path", "ping skipped reason=log_upload_off"); return }
        running = true
        // 닫을 때 stop() 이 ping 프로세스를 없애면 읽던 스레드에 예외가 난다. 어느 스레드에서 나도 앱을 죽이지 않게 받는다(0.1.20 충돌).
        thread = Bg.thread("path-probe") {
            try {
                while (running) cycle()
            } finally {
                if (!running) AppLog.i("Path", "ping stopped reason=closed")
            }
        }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        synchronized(procs) { procs.forEach { it.destroy() } }
    }

    private data class Under(val network: Network, val lp: LinkProperties, val kind: String)

    private fun underlying(cm: ConnectivityManager): Under? {
        @Suppress("DEPRECATION")
        val nets = cm.allNetworks
        val found = nets.mapNotNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
            val kind = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
                else -> "other"
            }
            val lp = cm.getLinkProperties(n) ?: return@mapNotNull null
            Under(n, lp, kind)
        }
        return found.firstOrNull { it.kind == "wifi" } ?: found.firstOrNull()
    }

    private fun cycle() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val under = underlying(cm)
        val vpnLp = cm.activeNetwork?.let { n ->
            cm.getNetworkCapabilities(n)?.takeIf { it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }?.let { cm.getLinkProperties(n) }
        }
        // 게이트웨이는 LAN(Wi-Fi·유선)에만 있다. 셀룰러의 기본 경로 게이트웨이는 핑에 답하지 않아 늘 `gw=lan 100%` 로 남았다(0.1.20 실기기 135줄):
        // 셀룰러면 재지 않고 gw=none(0.1.21).
        val gw: InetAddress? = under?.takeIf { it.kind == "wifi" || it.kind == "eth" }
            ?.lp?.routes?.firstOrNull { it.isDefaultRoute && it.hasGateway() && it.gateway is Inet4Address }?.gateway
        val gwKey = "${under?.kind}|${under?.lp?.interfaceName}|${gw?.hostAddress}"
        val gwChanged = lastGwKey != null && lastGwKey != gwKey
        lastGwKey = gwKey

        val inet = InetAddress.getByName(INET)
        // VPN 경로표가 그 주소를 품으면 ICMP 는 터널로 간다(ping -I 로 묶어도 안드로이드 VPN 규칙을 못 피했다: 에뮬레이터 전체 터널에서 100% 손실).
        val gwViaVpn = gw != null && vpnLp?.routes?.any { it.matches(gw) } == true
        val inetViaVpn = vpnLp?.routes?.any { it.matches(inet) } == true

        val gwJob = if (gw != null && !gwViaVpn) launch { ping(gw.hostAddress!!) } else null
        // 터널을 지나는 1.1.1.1 은 밑단 망에 묶은 UDP(DNS 질의)로 잰다. 묶기가 막혀 있으면(우회 안 되는 VPN) 터널로 ICMP 를 잰다.
        val inetJob = if (inetViaVpn && under != null && bypassAllowed != false) launch { udpDns(under.network) } else launch { ping(INET) }
        val srvJob = launch { ping(srvHost) }
        val gwRes = gwJob?.await()
        val inetRes = inetJob.await()
        val srvRes = srvJob.await()
        if (!running) return

        val pathInet = when {
            !inetViaVpn -> under?.kind ?: "none"
            inetRes.error == "bind_eperm" -> "vpn_no_bypass"
            bypassAllowed == true -> "${under?.kind}_udp53"
            else -> "vpn"
        }
        val inetText = if (inetRes.error == "bind_eperm") "not_measured" else inetRes.describe()
        val gwText = when {
            gw == null -> "none"
            gwViaVpn -> "lan not_measured_vpn_routed"
            else -> "lan ${gwRes!!.describe()}"
        }
        val transport = listOfNotNull(under?.kind, if (vpnLp != null) "vpn" else null).joinToString("+").ifEmpty { "none" }
        AppLog.i("Path", "gw=$gwText inet=$INET $inetText path_inet=$pathInet srv=$srvHost ${srvRes.describe()} transport=$transport" +
            if (gwChanged) " gw_changed=true" else "")
    }

    /** 밑단 망에 UDP 를 묶을 수 있나. null 은 아직 모름. 한 번 EPERM 이면 이 화면 동안 다시 묶지 않고 터널로 잰다. */
    @Volatile private var bypassAllowed: Boolean? = null

    /**
     * 1.1.1.1:53 에 DNS 질의 [COUNT] 개를 0.2초 간격으로 보내고 1초 안의 답을 센다(ICMP 대신, 터널 밖으로 묶기 위해).
     * 손실·왕복은 ICMP 와 거의 같지만, DNS 서버가 바쁘면 조금 늦을 수 있다.
     */
    private fun udpDns(network: Network): PingResult {
        val sock = java.net.DatagramSocket()
        try {
            try {
                network.bindSocket(sock)
                if (bypassAllowed != true) AppLog.i("Path", "inet_bind ok")
                bypassAllowed = true
            } catch (e: java.io.IOException) {
                if (bypassAllowed != false) AppLog.i("Path", "inet_bind failed err=${e.javaClass.simpleName} action=measure_via_vpn_next")
                bypassAllowed = false
                return PingResult(0, 0, null, null, error = "bind_eperm")
            }
            val dst = InetAddress.getByName(INET)
            val sentAt = LongArray(COUNT)
            val rtts = java.util.Collections.synchronizedList(mutableListOf<Double>())
            val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
            val t0 = System.nanoTime()
            val reader = Thread({
                val buf = ByteArray(512)
                sock.soTimeout = 200
                val endAt = t0 + (COUNT * 200L + 1_000L) * 1_000_000L
                while (System.nanoTime() < endAt && running) {
                    val pkt = java.net.DatagramPacket(buf, buf.size)
                    try { sock.receive(pkt) } catch (_: java.net.SocketTimeoutException) { continue } catch (_: Exception) { break }
                    if (pkt.length < 2) continue
                    val id = ((buf[0].toInt() and 0xff) shl 8) or (buf[1].toInt() and 0xff)
                    val i = id - ID_BASE
                    if (i !in 0 until COUNT || sentAt[i] == 0L || !seen.add(i)) continue
                    val ms = (System.nanoTime() - sentAt[i]) / 1e6
                    if (ms <= 1_000) rtts += ms
                }
            }, "path-udp").apply { isDaemon = true; start() } // 본문이 모든 예외를 받는다
            var sent = 0
            for (i in 0 until COUNT) {
                if (!running) break
                val q = dnsQuery(ID_BASE + i)
                sentAt[i] = System.nanoTime()
                quietly { sock.send(java.net.DatagramPacket(q, q.size, dst, 53)); sent++ }
                Thread.sleep(200)
            }
            reader.join()
            val list = synchronized(rtts) { rtts.toList() }
            return PingResult(sent, list.size, list.takeIf { it.isNotEmpty() }?.average(), list.maxOrNull())
        } finally {
            sock.close()
        }
    }

    /** "one.one.one.one" A 질의. */
    private fun dnsQuery(id: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf((id shr 8).toByte(), id.toByte(), 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in listOf("one", "one", "one", "one")) { out.write(label.length); out.write(label.toByteArray()) }
        out.write(byteArrayOf(0, 0, 1, 0, 1))
        return out.toByteArray()
    }

    private class Job(val t: Thread, var r: PingResult? = null) {
        fun await(): PingResult { t.join(); return r ?: PingResult(0, 0, null, null, error = "no_result") }
    }

    private fun launch(work: () -> PingResult): Job {
        lateinit var job: Job
        val t = Thread({ Bg.guard("path_ping") { job.r = work() } }, "ping")
        job = Job(t)
        t.isDaemon = true
        t.start()
        return job
    }

    private fun ping(target: String): PingResult {
        val cmd = mutableListOf(PING, "-n", "-c", "$COUNT", "-i", "0.2", "-W", "1", "-w", "$DEADLINE_S")
        cmd += target
        val p = try {
            ProcessBuilder(cmd).redirectErrorStream(true).start()
        } catch (t: Throwable) {
            return PingResult(0, 0, null, null, error = "exec_${t.javaClass.simpleName}")
        }
        procs += p
        try {
            // stop() 이 다른 스레드에서 프로세스를 없애면 읽기가 InterruptedIOException("read interrupted by close()")으로 끝난다.
            val out = try {
                p.inputStream.bufferedReader().readText()
            } catch (e: java.io.IOException) {
                return PingResult(0, 0, null, null, error = if (running) "io_${e.javaClass.simpleName}" else "closed")
            }
            if (!p.waitFor(15, TimeUnit.SECONDS)) { p.destroy(); return PingResult(0, 0, null, null, error = "timeout") }
            return PingParse.parse(out, p.exitValue())
        } finally {
            procs -= p
        }
    }

    companion object {
        const val PING = "/system/bin/ping"
        const val INET = "1.1.1.1"
        private const val ID_BASE = 0x5200
        const val COUNT = 25
        /** 답이 없을 때 ping 이 오래 붙잡지 않게 묶음 전체 마감(초). 에뮬레이터에서 닿지 않는 주소 핑이 38초 넘게 안 끝났다. */
        const val DEADLINE_S = 6
    }
}
