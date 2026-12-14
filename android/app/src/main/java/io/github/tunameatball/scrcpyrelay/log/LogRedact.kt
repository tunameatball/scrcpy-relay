package io.github.tunameatball.scrcpyrelay.log

/**
 * 로그에 IP 를 남기지 않는다(0.1.21). 0.1.20 실기기 로그에 폰의 Wi-Fi(LAN) 주소가 예외 메시지(`from /192.168.x.x`)와
 * 잡은 logcat 줄로 7번 들어갔다. AppLog 가 쓰기 직전에 줄 전체(메시지·스택·Logcat 줄 포함)에 한 번 건다.
 * - 남김: 사용자가 넣은 서버 주소([keep]), 기준점 1.1.1.1, 0.0.0.0, 127.0.0.1.
 * - 그 밖의 IPv4 는 종류 낱말로: lan(10/8·172.16/12·192.168/16·169.254/16) · cgnat(100.64/10) · public. IPv6 는 v6.
 * 판 번호(0.1.20)·빌드 번호처럼 넷이 아닌 것은 건드리지 않는다. 네 마디 판 번호는 IP 로 보일 수 있다(드물어 받아들인다).
 */
object LogRedact {
    val ALWAYS_KEEP = setOf("1.1.1.1", "0.0.0.0", "127.0.0.1")

    private val v4 = Regex("""(?<![\d.])(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?!\d)(?!\.\d)""")
    // 여덟 마디 꼴, 또는 :: 가 든 줄인 꼴. 시각(08:15:53)·MAC 같은 콜론 나열은 :: 가 없고 여덟 마디가 아니라 걸리지 않는다.
    private val h = "[0-9A-Fa-f]{1,4}"
    private val v6 = Regex("""(?<![0-9A-Za-z:])(?:(?:$h:){7}$h|(?:$h:){1,7}:(?:$h(?::$h)*)?|::$h(?::$h)*)(?:%\w+)?(?![0-9A-Za-z:])""")

    fun redact(line: String, keep: Set<String> = emptySet()): String {
        if (line.indexOf('.') < 0 && line.indexOf(':') < 0) return line
        var out = v4.replace(line) { m ->
            val o = m.groupValues.drop(1).map { it.toInt() }
            val text = m.value
            when {
                o.any { it > 255 } -> text
                text in ALWAYS_KEEP || text in keep -> text
                else -> classV4(o)
            }
        }
        if (out.contains("::") || out.count { it == ':' } >= 7) {
            out = v6.replace(out) { m -> if (m.value in keep || m.value.none { it.isDigit() || it in "abcdefABCDEF" } ) m.value else "v6" }
        }
        return out
    }

    private fun classV4(o: List<Int>): String = when {
        o[0] == 10 -> "lan"
        o[0] == 172 && o[1] in 16..31 -> "lan"
        o[0] == 192 && o[1] == 168 -> "lan"
        o[0] == 169 && o[1] == 254 -> "lan"
        o[0] == 100 && o[1] in 64..127 -> "cgnat"
        o[0] == 127 -> "loopback"
        else -> "public"
    }
}
