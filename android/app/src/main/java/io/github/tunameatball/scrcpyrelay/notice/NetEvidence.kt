package io.github.tunameatball.scrcpyrelay.notice

/**
 * 영상이 늦을 때 네트워크 탓인지(UDP 만). [LagDetector] 는 늦은 것만 알고 어디서 늦었는지는 모르므로, 근거가 있을 때만 네트워크라고 말한다.
 * - 최근 3초에 NACK 를 보냈거나(잃은 것을 다시 받느라 기다렸다), FEC 로 메운 프레임이 받은 패킷의 1% 를 넘었다. 드문 손실은 FEC 가 기다림 없이 메워 화면이 늦지 않는다.
 * - 최근 3초의 왕복이 지난 60초의 가장 짧은 값보다 80ms, 그리고 절반 넘게 길다(가까운 와이파이의 잔떨림과 먼 회선의 원래 긴 왕복을 거른다).
 * 왕복이 평소와 같으면 [RELAY](중계기나 안드로이드 쪽에서 늦었다), 왕복을 모르면 [UNKNOWN]. 받기 스레드와 영상 스레드가 함께 부른다.
 */
class NetEvidence {
    data class Verdict(val cause: String, val rttMs: Long? = null, val rttBaseMs: Long? = null, val fecN: Int? = null, val nackN: Int? = null) {
        val net get() = cause == NET
        /** 로그 칸(모르면 -). */
        fun fields() = "cause=$cause rtt_ms=${rttMs ?: "-"} rtt_base_ms=${rttBaseMs ?: "-"} fec_n=${fecN ?: "-"} nack_n=${nackN ?: "-"}"
    }

    private class Rtt(val at: Long, val ms: Long)
    private class Count(val at: Long, val fec: Int, val nack: Int, val pkts: Long)

    private val rtts = ArrayDeque<Rtt>()
    private val counts = ArrayDeque<Count>()

    @Synchronized fun onRtt(rttMs: Long, nowMs: Long) {
        rtts.addLast(Rtt(nowMs, rttMs))
        while (nowMs - rtts.first().at > BASE_MS) rtts.removeFirst()
    }

    /** 세션 누계(FEC 로 메운 프레임, 보낸 NACK, 받은 패킷). 핑과 같이 1초마다. */
    @Synchronized fun onCount(fec: Int, nack: Int, pkts: Long, nowMs: Long) {
        counts.addLast(Count(nowMs, fec, nack, pkts))
        while (counts.size > 1 && nowMs - counts[1].at >= WINDOW_MS) counts.removeFirst()
    }

    @Synchronized fun judge(nowMs: Long): Verdict {
        val a = counts.firstOrNull(); val b = counts.lastOrNull()
        val fec = if (a != null && b != null) b.fec - a.fec else 0
        val nack = if (a != null && b != null) b.nack - a.nack else 0
        val pkts = if (a != null && b != null) b.pkts - a.pkts else 0
        val rtt = rtts.filter { nowMs - it.at <= WINDOW_MS }.maxOfOrNull { it.ms }
        val base = if (rtts.size >= MIN_RTTS) rtts.minOf { it.ms } else null
        val cause = when {
            nack > 0 || (pkts > 0 && fec >= pkts * FEC_RATIO) -> NET
            rtt == null || base == null -> UNKNOWN
            rtt - base >= maxOf(RISE_MS, base / 2) -> NET
            else -> RELAY
        }
        return Verdict(cause, rtt, base, fec, nack)
    }

    companion object {
        const val NET = "net"
        const val RELAY = "relay"
        const val UNKNOWN = "unknown"
        private const val WINDOW_MS = 3_000L
        private const val BASE_MS = 60_000L
        private const val RISE_MS = 80L
        private const val MIN_RTTS = 3
        private const val FEC_RATIO = 0.01
    }
}
