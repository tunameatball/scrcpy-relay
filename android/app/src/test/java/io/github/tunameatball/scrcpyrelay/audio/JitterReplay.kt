package io.github.tunameatball.scrcpyrelay.audio

/**
 * 실기기 로그(0.3.1)의 5초 Stats `aud_gap_max_ms` 줄을 패킷 도착 시각으로 되살려, 재생 쪽 배선([AudioPlayer.playLoop] 과 같은 차례)을
 * 거쳐 [AudioRegulator]·[TargetController] 에 흘린다. 안드로이드 없이 목표 바뀜·underrun 을 잰다.
 *
 * 도착 모델: AAC 1024 프레임(21.33ms)마다 하나 보낸다. 지연 = 고른 흔들림 U(0, [jitterMs]) + 빈틈. 창의 gap_max 가 [SPIKE_FROM_MS] 이상이면
 * 그 창 안 아무 데(시드 고정)에 그 길이의 빈틈을 하나 만든다 — 그 패킷부터 늦어진 것들이 빈틈 끝에 몰려 온다(UDP, 순서 유지, 잃음 없음).
 * 고른 흔들림은 창들의 aud_gap_p95_ms 에 맞춘다(LTE 25~32 → 11ms, Wi-Fi 25~28 → 7ms).
 */
object JitterReplay {
    const val PKT_FRAMES = 1024
    const val SR = 48_000
    const val PKT_MS = PKT_FRAMES * 1000.0 / SR
    const val WINDOW_MS = 5_000
    const val SPIKE_FROM_MS = 45

    data class Result(
        val targetChanges: Int,
        val ups: Int,
        val downs: Int,
        val underruns: Int,
        val meanTargetMs: Double,
        val peakTargetMs: Int,
        val meanLevelMs: Double,
        val gapP95Ms: Int,
        val gapMaxMs: Int,
        val driftMs: Long,
        val endTargetMs: Int,
        /** [tailFromMs] 뒤 목표 평균. */
        val tailMeanTargetMs: Double,
        val changes: List<Pair<Long, TargetController.Change>>,
    ) {
        override fun toString() = "changes=$targetChanges(up=$ups down=$downs) underruns=$underruns " +
            "target_mean=${"%.1f".format(meanTargetMs)} target_peak=$peakTargetMs level_mean=${"%.1f".format(meanLevelMs)} " +
            "drift_ms=$driftMs gap_p95=$gapP95Ms gap_max=$gapMaxMs"
    }

    /** 창마다 gap_max 줄로 도착 시각(ms) 을 만든다. */
    fun arrivals(gapMax: IntArray, jitterMs: Double, seed: Long): DoubleArray {
        val rnd = java.util.Random(seed)
        val totalMs = gapMax.size * WINDOW_MS
        val n = (totalMs / PKT_MS).toInt()
        // 창마다 빈틈 하나(시작 시각, 길이)
        val spikeAt = DoubleArray(gapMax.size) { -1.0 }
        for (w in gapMax.indices) if (gapMax[w] >= SPIKE_FROM_MS) spikeAt[w] = w * WINDOW_MS + 200 + rnd.nextDouble() * (WINDOW_MS - 400)
        val out = DoubleArray(n)
        var prev = 0.0
        var spikeEnd = -1.0 // 이 시각까지 보낸 것은 이 시각에 몰려 온다
        var w = 0
        for (i in 0 until n) {
            val sent = i * PKT_MS
            while (w < gapMax.size && spikeAt[w] >= 0 && spikeAt[w] <= sent) {
                spikeEnd = maxOf(spikeEnd, prev + gapMax[w]); w++
            }
            while (w < gapMax.size && spikeAt[w] < 0 && (w + 1) * WINDOW_MS <= sent) w++
            var a = sent + rnd.nextDouble() * jitterMs
            if (spikeEnd > a) a = spikeEnd
            if (a < prev) a = prev
            out[i] = a
            prev = a
        }
        return out
    }

    /**
     * 재생 배선을 흉내 낸다: 5ms 마다 [AudioRegulator.pull], 250ms 마다 [UnderrunJudge.poll] → [TargetController.onUnderrun],
     * [TargetController.tick](gaps.p95, 지난 tick 뒤 간격 최대), 목표가 바뀌면 regulator.targetMs 를 옮긴다(AudioPlayer.onTarget).
     */
    fun run(
        arrivalsMs: DoubleArray,
        initialTargetMs: Int,
        ctl: TargetController = TargetController(initialTargetMs),
        tailFromMs: Long = 0,
    ): Result {
        val reg = AudioRegulator(ctl.targetMs)
        val gaps = GapWindow()
        val judge = UnderrunJudge()
        val pkt = ShortArray(PKT_FRAMES * 2) { 1000 }
        val chunk = ShortArray(240 * 2)
        val changes = ArrayList<Pair<Long, TargetController.Change>>()
        val allGaps = ArrayList<Int>()
        var i = 0
        var pts = 0L
        var lastArrivalUs = 0L
        var lastTick = 0L
        var lastUnderruns = 0
        var targetSum = 0L
        var tailSum = 0L
        var tailN = 0L
        var levelSum = 0L
        var samples = 0L
        var peak = ctl.targetMs
        val endMs = arrivalsMs.last().toLong()
        var now = 0L
        fun onTarget(c: TargetController.Change) {
            reg.targetMs = c.toMs
            changes += now to c
            peak = maxOf(peak, c.toMs)
        }
        while (now <= endMs) {
            while (i < arrivalsMs.size && arrivalsMs[i] <= now) {
                val arrivalUs = (arrivalsMs[i] * 1000).toLong()
                if (lastArrivalUs > 0) {
                    val gap = (arrivalUs - lastArrivalUs) / 1000
                    gaps.add(arrivalUs / 1000, gap.toInt())
                    allGaps += gap.toInt()
                }
                lastArrivalUs = arrivalUs
                reg.push(pkt, pts)
                pts += PKT_FRAMES * 1_000_000L / SR
                i++
            }
            if (now - lastTick >= 250) {
                val prevTick = lastTick
                lastTick = now
                judge.poll(now, gaps.lastAt()) { gaps.maxSince(it) }?.let { (at, gap) ->
                    ctl.onUnderrun(at, gap)?.let { onTarget(it) }
                }
                ctl.tick(now, gaps.p95(), gaps.maxSince(prevTick))?.let { onTarget(it) }
            }
            reg.pull(chunk, now)
            val u = reg.underruns
            if (u != lastUnderruns) { lastUnderruns = u; judge.onUnderrun(now) }
            targetSum += reg.targetMs; levelSum += reg.levelMs; samples++
            if (now >= tailFromMs) { tailSum += reg.targetMs; tailN++ }
            now += 5
        }
        return Result(
            targetChanges = changes.size,
            ups = changes.count { it.second.toMs > it.second.fromMs },
            downs = changes.count { it.second.toMs < it.second.fromMs },
            underruns = reg.underruns,
            meanTargetMs = targetSum.toDouble() / samples,
            peakTargetMs = peak,
            meanLevelMs = levelSum.toDouble() / samples,
            gapP95Ms = io.github.tunameatball.scrcpyrelay.stats.Quantile.ofInts(allGaps, 95) ?: -1,
            gapMaxMs = allGaps.maxOrNull() ?: -1,
            driftMs = reg.driftFrames * 1000 / SR,
            endTargetMs = reg.targetMs,
            tailMeanTargetMs = if (tailN > 0) tailSum.toDouble() / tailN else Double.NaN,
            changes = changes,
        )
    }

    private fun parse(s: String) = s.split(',').map { it.trim().toInt() }.toIntArray()

    /** 실기기 LTE udp 14.6분 기록. 실제: aud_target_changes=36 aud_underrun_n=13 aud_drift_ms=410. */
    val LTE_2254 = parse(
        "31,35,56,122,36,39,35,35,100,42,35,36,39,47,47,37,40,34,35,35,107,34,38,31,35,33,33,35,34,39,116,35,34,108,40,105,35,104,33,96," +
            "99,119,39,40,36,51,47,37,41,96,38,36,38,35,32,34,37,36,33,31,36,34,87,47,33,35,112,38,39,103,36,103,110,35,32,33,32,103,35,38," +
            "57,34,36,32,39,38,32,32,42,34,36,31,36,31,32,36,33,114,32,32,35,33,32,31,30,32,31,38,35,31,33,31,28,31,34,33,29,28,106,31," +
            "33,34,33,37,30,31,31,55,33,36,36,36,32,35,34,35,38,45,43,41,110,37,32,105,35,34,35,35,55,36,38,36,42,40,36,35,104,39,123,40," +
            "101,104,111,37,38,36,44,46,104,35,38,99,84,40",
    )

    /** 실기기 LTE udp 16.5분 기록. 실제: aud_target_changes=40 aud_underrun_n=16 aud_drift_ms=544. 312 은 멈춤. */
    val LTE_2210 = parse(
        "33,94,35,35,79,41,32,134,38,48,114,49,91,84,38,122,104,122,113,119,40,115,38,41,37,36,37,47,36,42,104,97,33,37,34,39,112,35,71,36," +
            "75,122,34,36,38,36,36,34,100,34,106,43,91,37,37,312,42,102,34,116,35,38,114,37,36,40,92,107,36,31,108,31,50,36,37,32,48,35,31,31," +
            "34,31,109,34,35,31,31,43,34,102,32,36,33,33,34,31,34,34,34,34,109,43,33,27,103,102,34,30,37,36,32,34,110,35,35,31,33,34,36,34," +
            "35,116,34,55,106,37,35,34,32,37,32,37,38,38,37,36,68,34,35,31,41,38,40,41,33,33,31,34,38,34,38,33,34,35,102,41,90,36,36,40," +
            "46,110,33,108,38,38,104,96,38,36,36,35,108,45,46,126,36,38,36,49,35,41,36,42,36,35,39,44,37,39,40,37,112,120,106,38,109",
    )

    /** 실기기 Wi-Fi udp 17.6분 기록. 실제: aud_target_changes=1 aud_underrun_n=0 aud_drift_ms=9, 목표 40. */
    val WIFI_0543 = parse(
        "31,33,29,29,31,30,29,32,37,32,30,33,34,34,32,35,36,28,31,32,34,31,31,35,35,32,33,32,34,34,38,35,39,31,37,33,33,29,36,31," +
            "32,37,39,35,30,34,37,29,34,38,32,35,29,34,30,29,35,32,31,36,31,34,31,30,31,33,39,33,29,36,30,29,29,34,28,31,29,32,33,31," +
            "35,29,52,29,28,34,35,34,30,31,29,32,30,33,31,36,33,28,33,34,31,37,36,34,34,30,32,33,34,40,32,31,31,31,34,30,39,34,29,31," +
            "29,31,40,37,37,37,36,30,44,31,35,38,37,38,36,31,39,30,38,31,33,38,31,29,34,35,33,33,35,34,34,37,32,36,32,30,34,32,30,33," +
            "32,31,31,36,32,39,33,33,31,32,37,29,31,35,36,35,30,32,31,31,34,28,30,31,30,31,32,33,31,35,36,31,32,35,33,32,29,30,30,42," +
            "46,37,30,40,31,31,34,34,32,33,42",
    )

    const val LTE_JITTER_MS = 11.0
    const val WIFI_JITTER_MS = 7.0
}
