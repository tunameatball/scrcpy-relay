package io.github.tunameatball.scrcpyrelay.notice

import io.github.tunameatball.scrcpyrelay.notice.AfterReconnect.Seen
import io.github.tunameatball.scrcpyrelay.notice.AfterReconnect.Why
import org.junit.Assert.*
import org.junit.Test

class NoticeTest {
    @Test fun afterReconnect() {
        val a = Seen(60, 8000, h265 = true)
        assertEquals("H.265 H.264", "${a.codec} ${a.copy(h265 = false).codec}")
        for ((why, before, now, want) in listOf(
            Case(Why.LOST, null, a, null), // 첫 연결
            Case(Why.OURS, a, a, null), Case(Why.OURS, a, Seen(30, 4000, false), null), // 내가 바꿨다
            Case(Why.LOST, a, a, Notice.RECONNECTED),
            Case(Why.LOST, a, Seen(30, 8000, true), Notice.RECONNECTED),
            Case(Why.LOST, a, a.copy(h265 = false), Notice.CODEC),
            Case(Why.SHARED, a, a.copy(h265 = false), Notice.CODEC),
            Case(Why.SHARED, a, a.copy(fps = 30), Notice.SETTINGS),
            Case(Why.SHARED, a, a.copy(kbps = 4000), Notice.SETTINGS),
            Case(Why.SHARED, a, a, Notice.RECONNECTED),
        )) assertEquals("$why $before $now", want, AfterReconnect.pick(why, before, now))
    }
    private data class Case(val why: Why, val before: Seen?, val now: Seen, val want: Notice?)

    @Test fun gate() {
        val g = NoticeGate()
        assertTrue(g.allow(Notice.LAG, 3_000, 100))
        assertFalse(g.allow(Notice.LAG_NET, 3_000, 59_000)) // 밀림은 둘을 합쳐 1분에 한 번
        assertTrue(g.allow(Notice.CODEC, 3_000, 60_000))
        assertFalse(g.allow(Notice.LAG, 3_000, 62_999)) // 연결 알림이 떠 있다
        assertTrue(g.allow(Notice.LAG, 3_000, 63_000)) // 막힌 것은 1분을 새로 세지 않는다
        assertTrue(g.allow(Notice.RECONNECTED, 3_000, 63_100)) // 연결 알림은 늘
    }

    private fun cause(rtts: List<Long>, fec: Int = 0, nack: Int = 0): String {
        val e = NetEvidence()
        rtts.forEachIndexed { i, r -> e.onRtt(r, i * 1_000L); e.onCount(if (i == rtts.lastIndex) fec else 0, if (i == rtts.lastIndex) nack else 0, i * 800L, i * 1_000L) }
        return e.judge((rtts.size - 1) * 1_000L).cause
    }

    @Test fun netEvidence() {
        val calm = List(20) { 10L }
        assertEquals(NetEvidence.RELAY, cause(calm))
        assertEquals(NetEvidence.RELAY, cause(calm + 60L))
        assertEquals(NetEvidence.NET, cause(calm + 90L))
        assertEquals(NetEvidence.RELAY, cause(List(20) { 300L } + 420L)) // 먼 회선: 절반을 넘지 않았다
        assertEquals(NetEvidence.NET, cause(List(20) { 300L } + 460L))
        assertEquals(NetEvidence.RELAY, cause(calm + 90L + List(4) { 10L })) // 3초보다 앞의 일
        assertEquals(NetEvidence.NET, cause(calm, nack = 1))
        assertEquals(NetEvidence.RELAY, cause(calm, fec = 2)) // 드문 손실은 FEC 가 메웠다
        assertEquals(NetEvidence.NET, cause(calm, fec = 40))
        assertEquals(NetEvidence.UNKNOWN, cause(listOf(10L, 10L))) // 아직 견줄 값이 모자란다
        assertEquals(NetEvidence.UNKNOWN, NetEvidence().judge(5_000).cause)
    }

    @Test fun oldRttIsUnknown() {
        val e = NetEvidence()
        repeat(10) { e.onRtt(10, it * 1_000L) }
        assertEquals("cause=unknown rtt_ms=- rtt_base_ms=10 fec_n=0 nack_n=0", e.judge(20_000).fields())
    }
}
