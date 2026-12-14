package io.github.tunameatball.scrcpyrelay.vpn.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 내장 터널 켜기·끄기 순서(0.3.0): 가짜 backend 로. */
class TunnelCoreTest {
    private class Fake : TunnelCore.Backend {
        val starts = AtomicInteger(); val stops = AtomicInteger()
        @Volatile var gate: CountDownLatch? = null
        @Volatile var entered = CountDownLatch(1)
        @Volatile var fail: Throwable? = null
        override fun start() {
            starts.incrementAndGet(); entered.countDown()
            gate?.await(5, TimeUnit.SECONDS)
            fail?.let { throw it }
        }
        override fun stop() { stops.incrementAndGet() }
    }

    private fun core(f: Fake, log: MutableList<String>) = TunnelCore(f, now = { 0L }, log = { log += it })

    @Test fun concurrentUpStartsOnceAndSharesResult() {
        val f = Fake().apply { gate = CountDownLatch(1) }
        val log = Collections.synchronizedList(mutableListOf<String>())
        val c = core(f, log)
        val results = Collections.synchronizedList(mutableListOf<Boolean>())
        val t1 = Thread { results += c.up("reconnect") }.apply { start() }
        assertTrue(f.entered.await(2, TimeUnit.SECONDS))
        val t2 = Thread { results += c.up("connect") }.apply { start() }
        Thread.sleep(100)
        f.gate!!.countDown()
        t1.join(2000); t2.join(2000)
        assertEquals(1, f.starts.get())
        assertEquals(listOf(true, true), results.toList())
        assertEquals(1, log.count { it.startsWith("up ") })
    }

    @Test fun secondCallerUsesFailedResultWithoutRetrying() {
        val f = Fake().apply { gate = CountDownLatch(1); fail = IllegalStateException("x") }
        val c = core(f, mutableListOf())
        val results = Collections.synchronizedList(mutableListOf<Boolean>())
        val t1 = Thread { results += c.up("a") }.apply { start() }
        assertTrue(f.entered.await(2, TimeUnit.SECONDS))
        val t2 = Thread { results += c.up("b") }.apply { start() }
        Thread.sleep(100); f.gate!!.countDown(); t1.join(2000); t2.join(2000)
        assertEquals(1, f.starts.get())
        assertEquals(listOf(false, false), results.toList())
    }

    @Test fun downWhileTurningOnRunsRightAfterUp() {
        val f = Fake().apply { gate = CountDownLatch(1) }
        val log = Collections.synchronizedList(mutableListOf<String>())
        val c = core(f, log)
        val up = Thread { c.up("reconnect") }.apply { start() }
        assertTrue(f.entered.await(2, TimeUnit.SECONDS))
        assertTrue(c.turningOn)
        val down = Thread { c.down("back_exit") }.apply { start() }
        Thread.sleep(100)
        assertEquals(0, f.stops.get()) // 켜기를 기다린다
        f.gate!!.countDown(); up.join(2000); down.join(2000)
        assertEquals(1, f.stops.get())
        assertFalse(c.isUp)
        assertTrue(log.toString(), log.any { it.startsWith("down ") && it.contains("why=pending_after_up req=back_exit") })
    }

    @Test fun afterUpCanAskForImmediateDown() {
        val f = Fake()
        val log = mutableListOf<String>()
        val c = core(f, log).also { it.afterUp = { "back_exit" } }
        assertFalse(c.up("reconnect"))
        assertEquals(1, f.stops.get())
        assertTrue(log.last().contains("why=pending_after_up req=back_exit"))
    }

    @Test fun unreadableConfigIsReported() {
        val f = Fake().apply { fail = TunnelCore.ConfigUnreadable() }
        val log = mutableListOf<String>()
        val c = core(f, log)
        assertFalse(c.up("connect"))
        assertEquals(TunnelCore.CONFIG_UNREADABLE, c.lastError)
        assertTrue(log.last().contains("err=config_unreadable"))
        // 다음 시도는 다시 해 본다(기다린 호출이 아니다)
        f.fail = null
        assertTrue(c.up("connect"))
        assertEquals(null, c.lastError)
    }

    @Test fun downWhenOffDoesNothing() {
        val f = Fake(); val log = mutableListOf<String>()
        core(f, log).down("back_exit")
        assertEquals(0, f.stops.get()); assertTrue(log.isEmpty())
    }
}
