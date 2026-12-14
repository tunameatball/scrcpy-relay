package io.github.tunameatball.scrcpyrelay.connect

import android.content.SharedPreferences

/**
 * 연결할 곳(0.6.0): 중계기 주소·포트 하나. 앱은 늘 중계기로 붙는다(직접 연결 없음, protocol/PROTOCOL.md "공유 서버·attach").
 * 기본 주소는 빌드 때 정한다(`-PdefaultRelayHost`, 없으면 relay.example.com).
 * 이름은 소켓을 열기 전에 [HostResolver] 가 IP 로 바꾼다(캐시, 연결을 기다리게 하지 않음).
 */
data class Endpoints(
    val host: String = DEFAULT_HOST,
    val port: Int = DEFAULT_RELAY_PORT,
) {
    val isDefault: Boolean get() = host == DEFAULT_HOST && port == DEFAULT_RELAY_PORT

    /** 로그용 host:port. */
    val relay: String get() = "$host:$port"

    /** 화면에 보이는 꼴(입력칸·첫 화면·설정 모두 같은 "호스트:포트"). */
    val text: String get() = "$host:$port"

    companion object {
        @JvmField val DEFAULT_HOST: String = io.github.tunameatball.scrcpyrelay.BuildConfig.DEFAULT_RELAY_HOST
        const val DEFAULT_RELAY_PORT = io.github.tunameatball.scrcpyrelay.relay.RelayProtocol.PORT
        /** 이름 풀기가 처음부터 안 되면(캐시도 없음) 기본 이름은 이리로 붙는다(`-PfallbackRelayIp`). 비면 쓰지 않는다. */
        @JvmField val FALLBACK_IP: String = io.github.tunameatball.scrcpyrelay.BuildConfig.FALLBACK_RELAY_IP
    }
}

/** 칸 하나씩 검사(0.2.1). 오류 문구는 칸 아래에 따로 보인다. */
object Validate {
    private val IPV4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val LABEL = Regex("""^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$""")

    /** IPv4(0~255 네 칸) 또는 호스트 이름(RFC 1123: 글자·숫자·하이픈, 마디 63자, 전체 253자). 숫자만으로 된 네 마디는 IPv4 로만 본다. */
    fun host(s: String): Boolean {
        if (s.isEmpty() || s.length > 253) return false
        IPV4.matchEntire(s)?.let { m -> return m.groupValues.drop(1).all { it.toInt() in 0..255 && (it.length == 1 || !it.startsWith("0")) } }
        if (s.all { it.isDigit() || it == '.' }) return false
        return s.split(".").all { LABEL.matches(it) }
    }

    /** 1~65535. 아니면 null. */
    fun port(s: String): Int? = s.trim().takeIf { it.isNotEmpty() && it.length <= 5 && it.all(Char::isDigit) }?.toInt()?.takeIf { it in 1..65535 }
}

/**
 * "호스트:포트" 한 칸. 포트를 빼면 27200. IPv4·이름을 받는다(IPv6·`http://`·빈칸은 아니다).
 */
object HostPort {
    sealed class Parsed {
        data class Ok(val e: Endpoints) : Parsed()
        /** [why]: empty|host|port — 칸 아래 안내 글을 고른다. */
        data class Bad(val why: String) : Parsed()
    }

    fun parse(text: String): Parsed {
        val t = text.trim()
        if (t.isEmpty()) return Parsed.Bad("empty")
        if (t.contains("://") || t.any { it.isWhitespace() } || t.count { it == ':' } > 1) return Parsed.Bad("host")
        val h = t.substringBefore(':')
        val port = if (t.contains(':')) Validate.port(t.substringAfter(':')) ?: return Parsed.Bad("port") else Endpoints.DEFAULT_RELAY_PORT
        // 이름은 대소문자를 가리지 않는다: 소문자로 둔다(캐시·비교가 한 가지가 되게).
        return if (Validate.host(h)) Parsed.Ok(Endpoints(h.lowercase(), port)) else Parsed.Bad("host")
    }
}

/** prefs 읽기·쓰기. */
object EndpointPrefs {
    const val KEY_RELAY_HOST = "relay_host"
    const val KEY_RELAY_PORT = "relay_port"

    /** 중계기 주소·포트를 읽는다. 저장 값이 없거나 틀리면 기본값. */
    fun load(p: SharedPreferences): Endpoints {
        val d = Endpoints()
        return if (p.contains(KEY_RELAY_HOST)) Endpoints(
            p.getString(KEY_RELAY_HOST, d.host)?.takeIf { Validate.host(it) } ?: d.host,
            p.getInt(KEY_RELAY_PORT, d.port).takeIf { it in 1..65535 } ?: d.port) else d
    }

    fun save(p: SharedPreferences, e: Endpoints) {
        p.edit().putString(KEY_RELAY_HOST, e.host).putInt(KEY_RELAY_PORT, e.port).apply()
    }
}

/** 연결 주소 칸 글 → 값(1.0.7 부터 "호스트:포트" 한 칸, 안드로이드 없이 시험). */
object EndpointsInput {
    /** 틀린 꼴이면 null. */
    fun read(text: String): Endpoints? = (HostPort.parse(text) as? HostPort.Parsed.Ok)?.e
}
