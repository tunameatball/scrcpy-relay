package io.github.tunameatball.scrcpyrelay.connect

import io.github.tunameatball.scrcpyrelay.scrcpy.Transport

/**
 * 보기 화면의 전송 길 고르기(0.2.0, 0.3.1 에서 ViewerActivity 에서 나눔). 처음엔 사용자가 고른 방식(udp → udp, tcp → tcp-relay),
 * 중계기에 못 붙으면 다음으로 내려가고 화면이 끝날 때까지 그대로 둔다. [trail] 은 로그의 transport= 값(udp>tcp-relay).
 */
class TransportSelector {
    @Volatile var now: Transport = Transport.TCP_RELAY; private set
    private val trailList = mutableListOf<String>()

    /** 처음 길. [forced] 는 시험용 지정. 0.6.0 부터 늘 중계기로 붙는다(udp·tcp-relay). */
    fun start(forced: Transport?, choice: String) {
        now = forced ?: TransportPref.firstTransport(choice)
        synchronized(trailList) { trailList.clear(); trailList += now.label }
    }

    fun trail(): String = synchronized(trailList) { trailList.joinToString(">") }

    /**
     * 이 길이 안 된다: 다음 길로 옮기고 그 길을 돌려준다. 중계기 자체에 닿지 않으면([relayDown]) 다른 길도 없으니 null(기다렸다 다시 한다).
     * udp 만 안 되면(첫 UDP 패킷이 없음) tcp-relay. 끝이면 null.
     */
    fun fallBack(relayDown: Boolean): Transport? {
        if (relayDown) return null
        val next = now.fallback() ?: return null
        now = next
        synchronized(trailList) { trailList += next.label }
        return next
    }

    companion object {
        /**
         * 중계기 주소: 시험용 [debugRelay](host:port)가 있으면 그것, 아니면 첫 화면이 넘긴 값. 값이 비었거나 포트가 이상하면
         * [fallbackHost] 의 기본 포트(0.6.0 부터 중계기는 끌 수 없다).
         */
        fun relayAddr(debugRelay: String?, extraHost: String?, extraPort: Int, fallbackHost: String, defaultPort: Int): Pair<String, Int> {
            debugRelay?.let { r -> return r.substringBeforeLast(":") to (r.substringAfterLast(":").toIntOrNull() ?: defaultPort) }
            val h = extraHost.orEmpty()
            return if (h.isEmpty() || extraPort !in 1..65535) fallbackHost to defaultPort else h to extraPort
        }
    }
}
