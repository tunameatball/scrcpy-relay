package io.github.tunameatball.scrcpyrelay.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioTuningTest {
    @Test fun initialByTransport() {
        assertEquals(50, TargetController.initialFor("transport=wifi rssi=-50"))
        assertEquals(70, TargetController.initialFor("transport=cell dbm=-100"))
    }

    /** underrun 이면 +20, 2초 안의 두 번째는 무시, 200 이 천장. */
    @Test fun upOnUnderrunWithCooldownAndCeiling() {
        val c = TargetController(50)
        assertEquals(TargetController.Change(50, 70, "up_underrun"), c.onUnderrun(1_000))
        assertNull(c.onUnderrun(2_500))
        assertEquals(90, c.onUnderrun(3_000)!!.toMs)
        var t = 3_000L
        repeat(20) { t += 2_000; c.onUnderrun(t) }
        assertEquals(200, c.targetMs)
        assertNull(c.onUnderrun(t + 5_000))
    }

    /** 200ms 넘는 멈춤이 만든 underrun 은 목표를 올리지도, 안정 셈을 다시 시작하지도 않는다. */
    @Test fun stallUnderrunDoesNotRaise() {
        val c = TargetController(50)
        c.tick(0, null)
        assertNull(c.onUnderrun(10_000, 300))
        assertEquals(50, c.targetMs)
        assertEquals(70, c.onUnderrun(12_000, 120)!!.toMs)
        val c2 = TargetController(70)
        c2.tick(0, null)
        c2.onUnderrun(20_000, 400)
        assertEquals(60, c2.tick(30_000, null)!!.toMs) // 멈춤 underrun 은 30초 셈을 막지 않는다
        val w = GapWindow()
        for (i in 0 until 10) w.add(i * 100L, if (i == 7) 250 else 21)
        assertEquals(250, w.maxSince(500))
        assertEquals(21, w.maxSince(800))
    }

    /** underrun 은 다음 패킷이 와서 그 빈틈 길이를 알 때 판단한다. 1초 넘게 안 오면 멈춤. */
    @Test fun underrunJudgedAfterNextPacket() {
        val w = GapWindow()
        var t = 0L
        repeat(100) { t += 21; w.add(t, 21) }
        val j = UnderrunJudge()
        j.onUnderrun(t + 60)
        assertNull(j.poll(t + 100, w.lastAt()) { w.maxSince(it) }) // 아직 다음 패킷 없음
        t += 350; w.add(t, 350) // 350ms 빈틈 뒤 도착
        assertEquals((t - 290) to 350, j.poll(t + 10, w.lastAt()) { w.maxSince(it) })
        val c = TargetController(50); c.tick(0, null)
        assertNull(c.onUnderrun(t, 350)) // 멈춤: 올리지 않는다
        j.onUnderrun(t + 100)
        assertEquals((t + 100) to Int.MAX_VALUE, j.poll(t + 1_200, w.lastAt()) { w.maxSince(it) })
        j.onUnderrun(t + 2_000)
        w.add(t + 2_080, 120)
        assertEquals((t + 2_000) to 120, j.poll(t + 2_100, w.lastAt()) { w.maxSince(it) })
    }

    /** 30초 동안 underrun 이 없으면 −10, 바닥 40. underrun 이 있으면 30초를 다시 센다. */
    @Test fun downWhenStableToFloor() {
        val c = TargetController(70)
        var t = 0L
        val changes = ArrayList<TargetController.Change>()
        while (t <= 200_000) { c.tick(t, null)?.let { changes += it }; t += 250 }
        assertEquals(listOf(60, 50, 40), changes.map { it.toMs })
        assertTrue(changes.all { it.why == "down_stable" })
        val c2 = TargetController(70)
        c2.tick(0, null)
        c2.onUnderrun(25_000)
        assertNull(c2.tick(31_000, null)) // underrun 뒤 30초가 안 됐다
    }

    /** underrun 난 목표 +10 아래로는 내리지 않는다. 5분마다 −10 풀리고, 빈틈 ≥80ms 가 3분 없으면 없어진다. 멈춤은 배우지 않는다. */
    @Test fun learnedFloor() {
        val c = TargetController(70)
        c.tick(0, null)
        assertEquals(90, c.onUnderrun(10_000, 110)!!.toMs)
        assertEquals(80, c.learnedFloorMs)
        var t = 10_000L
        val changes = ArrayList<TargetController.Change>()
        // 빈틈 100ms 가 1분마다: 바닥이 조용함으로 사라지지 않는다
        while (t < 300_000) { t += 250; c.tick(t, null, if (t % 60_000 == 0L) 100 else 30)?.let { changes += it } }
        assertEquals(listOf(80), changes.map { it.toMs }) // 90 → 80 에서 멈춘다(예전엔 40 까지)
        // 배운 지 5분: 바닥 70, 30초 뒤 한 번 더 내린다
        while (t < 340_000) { t += 250; c.tick(t, null, if (t % 60_000 == 0L) 100 else 30)?.let { changes += it } }
        assertEquals(70, c.learnedFloorMs)
        assertEquals(listOf(80, 70), changes.map { it.toMs })
        // 3분 넘게 빈틈이 없으면 바닥이 없어지고 30초마다 내려간다
        while (t < 700_000) { t += 250; c.tick(t, null, 30)?.let { changes += it } }
        assertEquals(0, c.learnedFloorMs)
        assertEquals(40, c.targetMs)
        // 멈춤 underrun 은 배우지 않는다
        val s = TargetController(70); s.tick(0, null)
        assertNull(s.onUnderrun(5_000, 400))
        assertEquals(0, s.learnedFloorMs)
        // 거듭 배우면 더 높은 쪽
        val u = TargetController(70); u.tick(0, null)
        u.onUnderrun(1_000, 110); u.onUnderrun(4_000, 110)
        assertEquals(100, u.learnedFloorMs)
        assertEquals(110, u.targetMs)
    }

    /** 도착 간격 p95 × 1.2 아래로는 내리지 않고, 그보다 낮으면 올린다. */
    @Test fun gapP95Floor() {
        val c = TargetController(50)
        assertEquals(TargetController.Change(50, 72, "up_gap"), c.tick(0, 60))
        var t = 0L
        while (t < 200_000) { t += 250; c.tick(t, 60) }
        assertEquals(72, c.targetMs)
        val w = GapWindow()
        assertNull(w.p95())
        for (i in 0 until 100) w.add(i * 21L, if (i % 15 == 0) 120 else 21)
        assertEquals(120, w.p95())
    }

    /** 목표가 바뀌면 av 기준도 그만큼 옮긴다(서기 전이면 모은 표본을). */
    @Test fun baselineFollowsTarget() {
        val j = AvJudge()
        var t = 0L
        while (t < 8_000) { j.onSample(150, t, t, true); t += 100 }
        j.shiftBase(20) // 서기 전: 표본이 170 으로
        while (t <= 13_000) { j.onSample(170, t, t, true); t += 100 }
        assertEquals(170, j.baseMs)
        j.shiftBase(-30)
        assertEquals(140, j.baseMs)
        // 옮긴 뒤 그 지연이면 고침 없음
        var fixes = 0
        while (t < 60_000) { if (j.onSample(140, t, t, true) != null) fixes++; t += 100 }
        assertEquals(0, fixes)
    }

    @Test fun trackBufferSizes() {
        val sr = 48_000
        val cap = TrackBuffer.capacityFrames(sr, 4810) // 테스트 폰 min 19240 바이트
        assertEquals(4810, cap)
        assertEquals(cap, TrackBuffer.initialFrames(0, sr, 192, cap)) // perf=0: 그대로 100ms
        assertEquals(960, TrackBuffer.initialFrames(1, sr, 192, cap)) // perf=1: 20ms
        assertEquals(1024, TrackBuffer.initialFrames(1, sr, 512, cap)) // burst 512 × 2
        assertEquals(960, TrackBuffer.initialFrames(1, sr, null, cap))
        assertEquals(1920, TrackBuffer.onUnderrun(960, cap))
        assertEquals(cap, TrackBuffer.onUnderrun(3840, cap))
        assertNull(TrackBuffer.onUnderrun(cap, cap))
    }

    /** hold 문턱은 쓰는 크기·burst 에서 나온다: 테스트 폰의 20ms 버퍼에서도 큐 18~20ms 면 켜진다(0.6.0 고정 20ms 는 꺼져 있었다). */
    @Test fun holdThresholdFollowsTrackBuffer() {
        val chunk = AudioPlayer.CHUNK_FRAMES // 5ms
        fun ms(f: Int) = f * 1000 / 48_000
        val phone = TrackBuffer.holdMinFrames(960, 192, chunk) // 테스트 폰 BT·스피커: 20ms, burst 4ms
        assertEquals(10, ms(phone))
        assertTrue(18 > ms(phone)) // underrun 때의 track_q_ms=18~20 이 문턱을 넘는다
        assertEquals(10, ms(TrackBuffer.holdMinFrames(960, null, chunk))) // burst 모름
        assertEquals(15, ms(TrackBuffer.holdMinFrames(960, 512, chunk))) // burst 2개가 버퍼보다 크면 버퍼 − 한 덩어리
        assertEquals(20, ms(TrackBuffer.holdMinFrames(4800, 1088, chunk))) // 에뮬레이터: perf=none 100ms, burst 22.7ms → 0.6.0 의 20ms 그대로
        assertEquals(10, ms(TrackBuffer.holdMinFrames(1920, 192, chunk))) // track underrun 으로 40ms 가 돼도 같다
        assertEquals(5, ms(TrackBuffer.holdMinFrames(240, 192, chunk))) // 버퍼가 한 덩어리뿐이면 한 덩어리
    }
}

class OutputLatencyTest {
    @org.junit.Test fun playLatencyAdvancesTimestamp() {
        // 9600 프레임 써 넣음, 타임스탬프: 10ms 전에 4800 프레임 재생 → 지금 5280 재생 → 4320 프레임 = 90ms
        org.junit.Assert.assertEquals(90, OutputLatency.playMs(9_600, 4_800, 0, 10_000_000, 48_000))
        org.junit.Assert.assertEquals(0, OutputLatency.playMs(100, 4_800, 0, 0, 48_000))
        org.junit.Assert.assertEquals(20, OutputLatency.ms(960, 48_000))
    }
}
