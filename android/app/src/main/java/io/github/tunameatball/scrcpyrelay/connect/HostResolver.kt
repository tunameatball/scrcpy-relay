package io.github.tunameatball.scrcpyrelay.connect

import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 중계기 이름 → IPv4(1.0.7). 소켓은 늘 IP 로 연다: 이름 풀기가 연결 시간을 늘리지 않게.
 *
 * - IPv4 글은 그대로([How.LITERAL]).
 * - 앞서 풀린 주소가 있으면 기다리지 않고 그것([How.CACHE]), 뒤에서 다시 푼다(연결마다·5분 넘은 캐시). 풀린 주소는 저장해 앱을 다시 열어도 쓴다.
 * - 없으면(처음 한 번) 최대 [TIMEOUT_MS] 기다려 푼다([How.OK]). 실패·시간 초과면 기본 이름만 [Endpoints.FALLBACK_IP] 로([How.FALLBACK]),
 *   다른 이름은 IP 없음([How.FAIL], 철자가 틀렸을 수 있다 — 엉뚱한 곳에 붙지 않게).
 * VPN 안에서 DNS 가 안 될 수 있다: 그래서 마지막으로 풀린 주소를 먼저 쓴다.
 */
object HostResolver {
    const val TIMEOUT_MS = 1_500L
    const val STALE_MS = 5 * 60_000L

    enum class How(val logName: String) { LITERAL("literal"), CACHE("cache"), OK("ok"), FALLBACK("fallback"), FAIL("fail") }

    /** [ip] 가 null 이면 붙을 곳이 없다([How.FAIL]). [why] 는 풀기가 실패한 까닭(timeout|unknown_host|no_ipv4). */
    data class Res(val host: String, val ip: String?, val how: How, val ms: Long, val why: String = "-") {
        fun log() = "host=$host how=${how.logName} ms=$ms ip=${ip ?: "-"}${if (why != "-") " why=$why" else ""}"
    }

    /** 저장소(앱: SharedPreferences). 시험에서는 바꿔 끼운다. */
    interface Store { fun get(host: String): Pair<String, Long>?; fun put(host: String, ip: String, at: Long) }

    @Volatile var store: Store? = null
    /** 시험용으로 바꿔 끼운다. 이름 → 첫 IPv4(없으면 null). */
    @Volatile var lookupFn: (String) -> String? = { h -> InetAddress.getAllByName(h).firstOrNull { it is Inet4Address }?.hostAddress }
    @Volatile var now: () -> Long = { System.currentTimeMillis() }
    /** 뒤에서 푼 결과가 바뀌었거나 실패했을 때 남길 한 줄(앱: AppLog). */
    @Volatile var log: (String) -> Unit = {}

    private val mem = ConcurrentHashMap<String, Pair<String, Long>>()
    private val refreshing = ConcurrentHashMap.newKeySet<String>()
    /** 뒤에서 푼 마지막 시각: 10초 안에는 다시 풀지 않는다(망이 없을 때 화면 갱신마다 헛걸음·로그가 쌓이지 않게). */
    private val lastTry = ConcurrentHashMap<String, Long>()
    private const val RETRY_MS = 10_000L
    private val exec = Executors.newCachedThreadPool { r -> Thread(r, "dns").apply { isDaemon = true } }

    private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    fun isLiteral(host: String) = IPV4.matches(host)

    /** 기다리지 않는다(화면 스레드 가능): 리터럴·캐시, 없으면 기본 이름은 FALLBACK_IP·다른 이름은 null. 캐시가 없거나 낡았으면 뒤에서 푼다. */
    fun cached(host: String): Res {
        if (isLiteral(host)) return Res(host, host, How.LITERAL, 0)
        val c = hit(host)
        if (c == null || now() - c.second > STALE_MS) refresh(host)
        return when {
            c != null -> Res(host, c.first, How.CACHE, 0)
            host == Endpoints.DEFAULT_HOST && Endpoints.FALLBACK_IP.isNotEmpty() -> Res(host, Endpoints.FALLBACK_IP, How.FALLBACK, 0, "no_cache")
            else -> Res(host, null, How.FAIL, 0, "no_cache")
        }
    }

    /**
     * 연결 직전(화면 스레드에서 부르지 않는다): 캐시가 있으면 그것을 바로 주고 뒤에서 새로 푼다(다음 연결이 새 주소를 쓴다).
     * 없으면 최대 [TIMEOUT_MS] 기다려 푼다.
     */
    fun forConnect(host: String): Res {
        if (isLiteral(host)) return Res(host, host, How.LITERAL, 0)
        hit(host)?.let { c -> refresh(host); return Res(host, c.first, How.CACHE, 0) }
        return resolveNow(host)
    }

    /** 지금 푼다(최대 [TIMEOUT_MS]). 풀리면 캐시에 넣는다. */
    fun resolveNow(host: String): Res {
        val g = gen
        val t0 = System.nanoTime()
        val f = exec.submit<String?> { lookupFn(host) }
        val (ip, why) = try {
            f.get(TIMEOUT_MS, TimeUnit.MILLISECONDS)?.let { it to "-" } ?: (null to "no_ipv4")
        } catch (_: TimeoutException) { f.cancel(true); null to "timeout" }
        catch (e: java.util.concurrent.ExecutionException) { null to (if (e.cause is java.net.UnknownHostException) "unknown_host" else (e.cause?.javaClass?.simpleName ?: "error")) }
        val ms = (System.nanoTime() - t0) / 1_000_000
        if (ip != null) { if (g == gen) remember(host, ip); return Res(host, ip, How.OK, ms) }
        // 실패: 마지막으로 풀린 주소, 없으면 기본 이름만 FALLBACK_IP(-PfallbackRelayIp).
        hit(host)?.let { return Res(host, it.first, How.CACHE, ms, why) }
        return if (host == Endpoints.DEFAULT_HOST && Endpoints.FALLBACK_IP.isNotEmpty()) Res(host, Endpoints.FALLBACK_IP, How.FALLBACK, ms, why) else Res(host, null, How.FAIL, ms, why)
    }

    /** 뒤에서 한 번 푼다(같은 이름이 이미 돌고 있으면 건너뛴다). 바뀌었거나 실패하면 한 줄 남긴다. */
    fun refresh(host: String) {
        if (isLiteral(host)) return
        val t = now()
        if (lastTry[host]?.let { t - it < RETRY_MS } == true || !refreshing.add(host)) return
        lastTry[host] = t
        exec.execute {
            try {
                val before = hit(host)?.first
                val r = resolveNow(host)
                if (r.how != How.OK) log("refresh ${r.log()}")
                else if (r.ip != before) log("refresh ${r.log()} before=${before ?: "-"}")
            } finally { refreshing.remove(host) }
        }
    }

    private fun hit(host: String): Pair<String, Long>? =
        mem[host] ?: store?.get(host)?.also { mem[host] = it }

    private fun remember(host: String, ip: String) {
        val at = now()
        mem[host] = ip to at
        store?.put(host, ip, at)
    }

    /** 지우기 세대: 지우기 전에 시작한 풀기는 결과를 캐시에 넣지 않는다(시험 사이 섞임). */
    @Volatile private var gen = 0
    /** 시험용. */
    fun clearForTest() { gen++; mem.clear(); refreshing.clear(); lastTry.clear() }
}
