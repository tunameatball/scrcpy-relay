package io.github.tunameatball.scrcpyrelay.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReachProbeTest {
    private var clock = 0L
    private fun probe() = ReachProbe(now = { clock }, sleep = { clock += it })

    @Test fun succeedsAfterDroppedFirstTries() {
        // 처음 두 번은 300ms 시간 초과, 세 번째는 20ms 만에 붙는다: 0.3.1 의 1초 시도면 3초, 이제 약 0.9초.
        var n = 0
        val tries = mutableListOf<String>()
        val r = probe().run(8_000, { false }, connect = { t -> n++; if (n < 3) { clock += t; "SocketTimeoutException" } else { clock += 20; null } },
            onTry = { i, ms, res -> tries += "$i:$ms:$res" })
        assertTrue(r.ok); assertEquals(3, r.tries)
        assertEquals(300 + 150 + 300 + 150 + 20L, r.ms)
        assertEquals(listOf("1:300:SocketTimeoutException", "2:300:SocketTimeoutException", "3:20:ok"), tries)
    }

    @Test fun givesUpAtTotalAndHonoursCancel() {
        val r = probe().run(2_000, { false }, connect = { t -> clock += t; "SocketTimeoutException" }, onTry = { _, _, _ -> })
        assertFalse(r.ok); assertTrue(r.ms <= 2_000); assertEquals(4, r.tries) // 0,450,900,1350 에 시작, 1800 에는 300ms 가 안 들어가 멈춘다
        clock = 0
        var calls = 0
        val c = probe().run(8_000, { calls >= 2 }, connect = { calls++; clock += 300; "x" }, onTry = { _, _, _ -> })
        assertFalse(c.ok); assertEquals(2, c.tries)
    }
}

class NetChangeDebouncerTest {
    private val posted = mutableListOf<Pair<Long, Runnable>>()
    @Test fun burstOfChangesFiresOnceWithAllReasons() {
        val fired = mutableListOf<String>()
        val d = NetChangeDebouncer(post = { ms, r -> posted += ms to r }, cancel = { r -> posted.removeAll { it.second === r } }) { fired += it }
        d.changed("vpn_available"); d.changed("default_vpn"); d.changed("validated"); d.changed("vpn_available")
        assertEquals(1, posted.size); assertEquals(500L, posted[0].first)
        posted.removeAt(0).second.run()
        assertEquals(listOf("vpn_available,default_vpn,validated"), fired)
        d.changed("default_cell"); d.stop()
        assertTrue(posted.isEmpty())
    }
}
