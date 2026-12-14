package io.github.tunameatball.scrcpyrelay.stats

import org.junit.Assert.assertEquals
import org.junit.Test

class StallKindTest {
    /** 0.1.20 실기기: 도착 1006ms, 서버 쪽 프레임 간격 950ms → 서버. */
    @Test fun serverGapIsSrc() = assertEquals("src", StallKind.classify(1006, 950))

    /** 망이 붙잡았다가 몰아 보냄: pts 는 다음 프레임 간격(16ms) 그대로. */
    @Test fun networkHoldIsNet() = assertEquals("net", StallKind.classify(800, 17))

    /** 정지 화면 되풀이(100ms) 사이의 짧은 망 멈춤도 망. */
    @Test fun repeatIntervalIsNet() = assertEquals("net", StallKind.classify(400, 100))

    @Test fun unknownPtsIsNet() = assertEquals("net", StallKind.classify(600, null))

    @Test fun boundary() {
        assertEquals("src", StallKind.classify(1000, 700))
        assertEquals("net", StallKind.classify(1000, 699))
    }

    /** 첫 화면 전·뒤 3초 안은 시작 구간, 그 뒤는 아니다(실기기: 첫 화면 2초 뒤 531ms 멈춤). */
    @Test fun startupWindow() {
        assertEquals(true, StallKind.isStartup(null, 10_000))
        assertEquals(true, StallKind.isStartup(10_000, 12_000))
        assertEquals(true, StallKind.isStartup(10_000, 12_999))
        assertEquals(false, StallKind.isStartup(10_000, 13_000))
        assertEquals(false, StallKind.isStartup(10_000, 60_000))
    }

    /** 실기기 0.1.25: net 359ms 빈틈 바로 뒤 render 365ms — 겹친 몫을 빼면 10ms 라 render 멈춤이 아니다. */
    @Test
    fun renderGapInsideNetGapIsNotRender() {
        val ms = 1_000_000L
        val net0 = 1_000 * ms; val net1 = net0 + 359 * ms
        assertEquals(10L, StallKind.renderOnlyMs(net0 + 4 * ms, net1 + 10 * ms, net0, net1))
        // 패킷은 제때 왔는데 화면이 300ms 못 바뀜(디코더 막힘): 다 render 몫이다.
        assertEquals(300L, StallKind.renderOnlyMs(5_000 * ms, 5_300 * ms, net0, net1))
        // 반쯤 겹침: 겹치지 않은 260ms 가 남는다.
        assertEquals(260L, StallKind.renderOnlyMs(net1 - 100 * ms, net1 + 260 * ms, net0, net1))
        // 아직 패킷 빈틈이 없었다(0, 0).
        assertEquals(280L, StallKind.renderOnlyMs(net0, net0 + 280 * ms, 0, 0))
    }

    /** 실기기 0.3.1: IDR 을 읽고(52ms) 디코더 만들기 713ms 뒤에야 다음 readPacket 을 불렀다 → 빈틈 717 의 거의 전부가 앱 몫. */
    @Test fun appBusy() {
        assertEquals("713", StallKind.appBusyMs(1_000_000_000L, 1_713_400_000L))
        assertEquals("0", StallKind.appBusyMs(1_000_000_000L, 1_000_000_000L))
        assertEquals("0", StallKind.appBusyMs(2_000_000_000L, 1_000_000_000L)) // 시계가 거꾸로면 0
        assertEquals("-", StallKind.appBusyMs(0L, 1_000_000_000L)) // 앞 패킷 없음
    }

    /** 손실로 얼었다 키로 풀린 빈틈은 pts 간격이 길어도 loss(전에는 src 로 갈렸다). */
    @org.junit.Test fun lossFreezeIsLoss() {
        org.junit.Assert.assertEquals("src", StallKind.classify(2_234, 2_200))
        org.junit.Assert.assertEquals("loss", StallKind.classify(2_234, 2_200, lossFreeze = true))
        org.junit.Assert.assertEquals("loss", StallKind.classify(400, null, lossFreeze = true))
        org.junit.Assert.assertEquals("net", StallKind.classify(400, null))
    }
}
