package io.github.tunameatball.scrcpyrelay.vpn.tunnel

/**
 * 내장 WireGuard 설정(0.3.0): wg-quick 꼴 [Interface]·[Peer] 하나. 칸별로 검사하고, 로그에는 키를 가린 꼴만 낸다.
 * 안드로이드 없이 시험한다(WgConfTest). 터널을 켤 때는 [toWgQuick] 을 공식 라이브러리 Config.parse 에 넘긴다.
 */
data class WgConf(
    val privateKey: String = "",
    val addresses: List<String> = emptyList(),
    val dns: List<String> = emptyList(),
    val mtu: Int? = null,
    val listenPort: Int? = null,
    val peerPublicKey: String = "",
    val presharedKey: String? = null,
    val endpoint: String = "",
    val allowedIps: List<String> = emptyList(),
    val keepalive: Int? = null,
) {
    /** 칸 이름(로그 `fields=` 에 쓴다. 값은 남기지 않는다). */
    enum class Field(val key: String) {
        PRIVATE_KEY("private_key"), ADDRESS("address"), DNS("dns"), MTU("mtu"), LISTEN_PORT("listen_port"),
        PEER_PUBLIC_KEY("peer_public_key"), PRESHARED_KEY("preshared_key"), ENDPOINT("endpoint"), ALLOWED_IPS("allowed_ips"),
        KEEPALIVE("keepalive"),
    }

    enum class Error { REQUIRED, KEY_FORMAT, CIDR, IP, MTU_RANGE, PORT_RANGE, ENDPOINT, KEEPALIVE_RANGE }

    /** 칸별 오류. 비면 모두 맞다. */
    fun validate(): Map<Field, Error> {
        val e = LinkedHashMap<Field, Error>()
        if (privateKey.isEmpty()) e[Field.PRIVATE_KEY] = Error.REQUIRED else if (!isKey(privateKey)) e[Field.PRIVATE_KEY] = Error.KEY_FORMAT
        if (addresses.isEmpty()) e[Field.ADDRESS] = Error.REQUIRED else if (!addresses.all(::isCidr)) e[Field.ADDRESS] = Error.CIDR
        if (!dns.all(::isIp)) e[Field.DNS] = Error.IP
        if (mtu != null && mtu !in MTU_MIN..MTU_MAX) e[Field.MTU] = Error.MTU_RANGE
        if (listenPort != null && listenPort !in 1..65535) e[Field.LISTEN_PORT] = Error.PORT_RANGE
        if (peerPublicKey.isEmpty()) e[Field.PEER_PUBLIC_KEY] = Error.REQUIRED else if (!isKey(peerPublicKey)) e[Field.PEER_PUBLIC_KEY] = Error.KEY_FORMAT
        if (presharedKey != null && !isKey(presharedKey)) e[Field.PRESHARED_KEY] = Error.KEY_FORMAT
        if (endpoint.isEmpty()) e[Field.ENDPOINT] = Error.REQUIRED else if (!isEndpoint(endpoint)) e[Field.ENDPOINT] = Error.ENDPOINT
        if (allowedIps.isEmpty()) e[Field.ALLOWED_IPS] = Error.REQUIRED else if (!allowedIps.all(::isCidr)) e[Field.ALLOWED_IPS] = Error.CIDR
        if (keepalive != null && keepalive !in 0..65535) e[Field.KEEPALIVE] = Error.KEEPALIVE_RANGE
        return e
    }

    /** 0.0.0.0/0·::/0 이 들어 있으면 경고(앱 전용 터널이라 그래도 보기 앱 통신에만 쓰인다). */
    val routesEverything: Boolean get() = allowedIps.any { it.trim() == "0.0.0.0/0" || it.trim() == "::/0" }

    /** wg-quick 꼴. 빈 칸은 쓰지 않는다. */
    fun toWgQuick(): String = buildString {
        appendLine("[Interface]")
        appendLine("PrivateKey = $privateKey")
        appendLine("Address = ${addresses.joinToString(", ")}")
        if (dns.isNotEmpty()) appendLine("DNS = ${dns.joinToString(", ")}")
        mtu?.let { appendLine("MTU = $it") }
        listenPort?.let { appendLine("ListenPort = $it") }
        appendLine()
        appendLine("[Peer]")
        appendLine("PublicKey = $peerPublicKey")
        presharedKey?.let { appendLine("PresharedKey = $it") }
        appendLine("Endpoint = $endpoint")
        appendLine("AllowedIPs = ${allowedIps.joinToString(", ")}")
        keepalive?.let { appendLine("PersistentKeepalive = $it") }
    }

    /** 로그·화면 요약용: 키 없이 주소·엔드포인트 호스트·서버 공개키 앞 8자. */
    fun summary(): String = "addr=${addresses.joinToString(",")} peer=${peerPublicKey.take(8)}… endpoint_set=${endpoint.isNotEmpty()} " +
        "allowed=${allowedIps.joinToString(",")} keepalive=${keepalive ?: "-"} mtu=${mtu ?: "-"} dns_n=${dns.size} psk=${presharedKey != null}"

    /** 바뀐 칸 이름(값 없이). */
    fun changedFields(other: WgConf): List<Field> = buildList {
        if (privateKey != other.privateKey) add(Field.PRIVATE_KEY)
        if (addresses != other.addresses) add(Field.ADDRESS)
        if (dns != other.dns) add(Field.DNS)
        if (mtu != other.mtu) add(Field.MTU)
        if (listenPort != other.listenPort) add(Field.LISTEN_PORT)
        if (peerPublicKey != other.peerPublicKey) add(Field.PEER_PUBLIC_KEY)
        if (presharedKey != other.presharedKey) add(Field.PRESHARED_KEY)
        if (endpoint != other.endpoint) add(Field.ENDPOINT)
        if (allowedIps != other.allowedIps) add(Field.ALLOWED_IPS)
        if (keepalive != other.keepalive) add(Field.KEEPALIVE)
    }

    /** 키를 드러내지 않는다(실수로 로그·예외에 찍혀도). */
    override fun toString(): String = "WgConf(${summary()})"

    companion object {
        const val MTU_MIN = 1280
        const val MTU_MAX = 1500

        /**
         * 파싱 실패. 메시지에 원문·키를 넣지 않는다(줄 번호와 까닭만). 메시지는 로그용이고,
         * 화면 문구는 [kind]·[line]·[name] 으로 TunnelText.parseError 가 만든다(영어·한국어).
         */
        class ParseError(message: String, val kind: Kind, val line: Int = 0, val name: String = "") : IllegalArgumentException(message)
        enum class Kind { TWO_PEERS, UNKNOWN_SECTION, NOT_PAIR, OUTSIDE_SECTION, NO_INTERFACE, NO_PEER, NOT_NUMBER }

        /**
         * wg-quick 원문 → WgConf. 모르는 줄([Interface] 의 PostUp 등)은 무시한다. [Peer] 는 하나만 받는다(보통의 클라이언트 설정).
         * 칸 값 검사는 [validate] 가 한다(여기서는 꼴만).
         */
        fun parse(text: String): WgConf {
            var section = ""
            var peers = 0
            val iface = HashMap<String, String>()
            val peer = HashMap<String, String>()
            for ((i, raw) in text.lines().withIndex()) {
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) continue
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length - 1).trim().lowercase()
                    if (section == "peer") { peers++; if (peers > 1) throw ParseError("[Peer] 가 둘 이상이에요(줄 ${i + 1})", Kind.TWO_PEERS, i + 1) }
                    else if (section != "interface") throw ParseError("모르는 묶음이에요(줄 ${i + 1})", Kind.UNKNOWN_SECTION, i + 1)
                    continue
                }
                val eq = line.indexOf('=')
                if (eq <= 0) throw ParseError("'이름 = 값' 꼴이 아니에요(줄 ${i + 1})", Kind.NOT_PAIR, i + 1)
                val k = line.substring(0, eq).trim().lowercase()
                val v = line.substring(eq + 1).trim()
                when (section) {
                    "interface" -> iface[k] = v
                    "peer" -> peer[k] = v
                    else -> throw ParseError("묶음([Interface]) 밖의 줄이에요(줄 ${i + 1})", Kind.OUTSIDE_SECTION, i + 1)
                }
            }
            if (iface.isEmpty()) throw ParseError("[Interface] 가 없어요", Kind.NO_INTERFACE)
            if (peers == 0) throw ParseError("[Peer] 가 없어요", Kind.NO_PEER)
            fun list(v: String?) = v?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            fun int(v: String?, name: String) = v?.let { it.toIntOrNull() ?: throw ParseError("$name 이 숫자가 아니에요", Kind.NOT_NUMBER, name = name) }
            return WgConf(
                privateKey = iface["privatekey"].orEmpty(),
                addresses = list(iface["address"]),
                dns = list(iface["dns"]),
                mtu = int(iface["mtu"], "MTU"),
                listenPort = int(iface["listenport"], "ListenPort"),
                peerPublicKey = peer["publickey"].orEmpty(),
                presharedKey = peer["presharedkey"]?.takeIf { it.isNotEmpty() },
                endpoint = peer["endpoint"].orEmpty(),
                // AllowedIPs 가 없으면 채우지 않는다: [validate] 가 ALLOWED_IPS 필수 오류로 낸다(어느 대역인지는 그 VPN 만 안다).
                allowedIps = list(peer["allowedips"]),
                keepalive = int(peer["persistentkeepalive"], "PersistentKeepalive")?.takeIf { it > 0 },
            )
        }

        /** 원문에서 키 줄 값을 가린다(로그·오류 보고에 원문을 써야 할 때). */
        fun redact(text: String): String = text.lines().joinToString("\n") { l ->
            val k = l.substringBefore('=').trim().lowercase()
            if (k == "privatekey" || k == "presharedkey") l.substringBefore('=') + "= (가림)" else l
        }

        /** base64 로 32바이트. */
        fun isKey(s: String): Boolean = runCatching { java.util.Base64.getDecoder().decode(s.trim()).size == 32 }.getOrDefault(false) && s.trim().length == 44

        fun isIp(s: String): Boolean = isIpv4(s) || isIpv6(s)

        private fun isIpv4(s: String): Boolean {
            val p = s.split(".")
            return p.size == 4 && p.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) && it.toInt() in 0..255 && (it.length == 1 || it[0] != '0') }
        }

        private fun isIpv6(s: String): Boolean = s.contains(':') && s.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' } &&
            runCatching { java.net.InetAddress.getByName(s) is java.net.Inet6Address }.getOrDefault(false)

        /** 주소/접두. IPv4 0~32, IPv6 0~128. */
        fun isCidr(s: String): Boolean {
            val t = s.trim()
            val slash = t.indexOf('/')
            if (slash < 0) return false
            val ip = t.substring(0, slash); val pre = t.substring(slash + 1).toIntOrNull() ?: return false
            return when {
                isIpv4(ip) -> pre in 0..32
                isIpv6(ip) -> pre in 0..128
                else -> false
            }
        }

        /** host:port 또는 [v6]:port. host 는 IPv4·호스트 이름. 포트 1~65535. */
        fun isEndpoint(s: String): Boolean {
            val t = s.trim()
            val (host, port) = if (t.startsWith("[")) {
                val close = t.indexOf(']'); if (close < 0 || close + 1 >= t.length || t[close + 1] != ':') return false
                t.substring(1, close) to t.substring(close + 2)
            } else {
                val c = t.lastIndexOf(':'); if (c <= 0) return false
                t.substring(0, c) to t.substring(c + 1)
            }
            val p = port.toIntOrNull() ?: return false
            if (p !in 1..65535) return false
            return if (t.startsWith("[")) isIpv6(host) else io.github.tunameatball.scrcpyrelay.connect.Validate.host(host)
        }
    }
}

/** 어느 길로 서버에 닿을지(0.3.0). */
object TunnelRoute {
    enum class Route {
        /** 이미 켜진 시스템 VPN(사용자가 다른 VPN 앱으로 켠 것)으로 닿는다: 그대로 쓴다. */
        EXTERNAL,
        /** 다른 VPN 이 켜져 있는데 서버에 안 닿는다: 내장 터널로 바꿀지 묻는다(안드로이드는 VPN 하나만). */
        ASK_SWITCH,
        /** VPN 이 없다: 내장 터널을 켠다. */
        EMBEDDED,
        /** VPN 없이도 닿는다(같은 LAN 안·에뮬레이터): 아무것도 켜지 않는다. */
        DIRECT,
    }

    /** 내장 설정이 있을 때만 부른다([EmbeddedPath]). */
    fun decide(systemVpnUp: Boolean, reachable: Boolean): Route = when {
        reachable && systemVpnUp -> Route.EXTERNAL
        reachable -> Route.DIRECT
        systemVpnUp -> Route.ASK_SWITCH
        else -> Route.EMBEDDED
    }
}

/**
 * 내장 터널 수명(0.3.0): 필요할 때 켜고, 뒤로(앱 끝)면 바로, 홈·앱 전환이면 60초 뒤 끈다. 보는 중에는 둔다.
 * 앱이 켠 것이 분명하니 "누가 켰나" 판단은 없다.
 */
object TunnelLifecycle {
    const val BACKGROUND_OFF_MS = 60_000L

    enum class Event { NEEDED, BACK_EXIT, BACKGROUND, FOREGROUND, VIEW_START, VIEW_END, UP_DONE }
    sealed class Action {
        object Up : Action()
        object DownNow : Action()
        data class DownAfter(val ms: Long) : Action()
        object CancelPendingDown : Action()
        object Keep : Action()
    }

    /** [exiting] 뒤로로 끝내는 중, [background] 앱 전체가 뒤에 있다. 켜는 중에 온 것을 켜기가 끝난 뒤(UP_DONE) 다시 본다. */
    data class State(val viewing: Boolean = false, val exiting: Boolean = false, val background: Boolean = false)

    fun on(event: Event, s: State): Pair<Action, State> = when (event) {
        Event.NEEDED -> Action.Up to s
        Event.VIEW_START -> Action.CancelPendingDown to s.copy(viewing = true)
        Event.VIEW_END -> Action.Keep to s.copy(viewing = false)
        Event.FOREGROUND -> Action.CancelPendingDown to s.copy(exiting = false, background = false)
        Event.BACK_EXIT -> Action.DownNow to s.copy(exiting = true)
        Event.BACKGROUND -> s.copy(background = true).let { (if (it.viewing) Action.Keep else Action.DownAfter(BACKGROUND_OFF_MS)) to it }
        Event.UP_DONE -> decide(s) to s
    }

    private fun decide(s: State): Action = when {
        s.viewing -> Action.Keep
        s.exiting -> Action.DownNow
        s.background -> Action.DownAfter(BACKGROUND_OFF_MS)
        else -> Action.Keep
    }
}

/**
 * 편집 화면 칸(글) ↔ [WgConf](0.3.0). 칸 편집과 원문 편집이 같은 검사를 거친다. 안드로이드 없이 시험한다.
 * 원문 편집에서 키 줄은 [MASK] 로 가려 보이고, 사용자가 그 값을 그대로 두면 지금 키를 쓴다(바꾼 값만 반영).
 */
object WgForm {
    const val MASK = "(가림)"

    data class Fields(
        val privateKey: String, val address: String, val dns: String, val mtu: String,
        val peerPublicKey: String, val presharedKey: String, val endpoint: String, val allowedIps: String, val keepalive: String,
    )

    fun fieldsOf(c: WgConf) = Fields(
        c.privateKey, c.addresses.joinToString(", "), c.dns.joinToString(", "), c.mtu?.toString().orEmpty(),
        c.peerPublicKey, c.presharedKey.orEmpty(), c.endpoint, c.allowedIps.joinToString(", "), c.keepalive?.toString().orEmpty(),
    )

    private fun list(s: String) = s.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    /** 칸 → 설정과 칸별 오류. 숫자 칸이 숫자가 아니면 범위 오류로 낸다. [base] 의 ListenPort 는 화면에 없어 그대로 둔다. */
    fun toConf(f: Fields, base: WgConf? = null): Pair<WgConf, Map<WgConf.Field, WgConf.Error>> {
        val extra = LinkedHashMap<WgConf.Field, WgConf.Error>()
        fun num(s: String, field: WgConf.Field, err: WgConf.Error): Int? {
            val t = s.trim(); if (t.isEmpty()) return null
            return t.toIntOrNull() ?: run { extra[field] = err; null }
        }
        val c = WgConf(
            privateKey = f.privateKey.trim(), addresses = list(f.address), dns = list(f.dns),
            mtu = num(f.mtu, WgConf.Field.MTU, WgConf.Error.MTU_RANGE), listenPort = base?.listenPort,
            peerPublicKey = f.peerPublicKey.trim(), presharedKey = f.presharedKey.trim().ifEmpty { null },
            endpoint = f.endpoint.trim(), allowedIps = list(f.allowedIps),
            keepalive = num(f.keepalive, WgConf.Field.KEEPALIVE, WgConf.Error.KEEPALIVE_RANGE)?.takeIf { it > 0 || extra.containsKey(WgConf.Field.KEEPALIVE) },
        )
        // keepalive 0 = 끔(빈 칸과 같다). 범위 밖 음수·큰 수는 검사로 잡게 그대로 둔다.
        val ka = f.keepalive.trim().toIntOrNull()
        val c2 = if (ka != null && (ka < 0 || ka > 65535)) c.copy(keepalive = ka) else c
        return c2 to (c2.validate() + extra)
    }

    /** 원문 편집에 보일 글: 키 줄은 [mask] 로 가린다(화면은 R.string.vpn_mask, 영어·한국어). */
    fun maskedText(c: WgConf, mask: String = MASK): String = c.toWgQuick().lines().joinToString("\n") { l ->
        val k = l.substringBefore('=').trim().lowercase()
        if ((k == "privatekey" || k == "presharedkey") && l.contains('=')) l.substringBefore('=').trimEnd() + " = " + mask else l
    }.trimEnd() + "\n"

    /** 원문 → 설정. 가린 값([mask] 또는 [MASK])은 [current] 의 키로 채운다(편집 중 앱 언어가 바뀌어도). 꼴이 틀리면 ParseError. */
    fun fromText(text: String, current: WgConf?, mask: String = MASK): Pair<WgConf, Map<WgConf.Field, WgConf.Error>> {
        val parsed = WgConf.parse(text)
        fun masked(v: String?) = v == mask || v == MASK
        val c = parsed.copy(
            privateKey = if (masked(parsed.privateKey)) current?.privateKey.orEmpty() else parsed.privateKey,
            presharedKey = if (masked(parsed.presharedKey)) current?.presharedKey else parsed.presharedKey,
        )
        return c to c.validate()
    }
}
