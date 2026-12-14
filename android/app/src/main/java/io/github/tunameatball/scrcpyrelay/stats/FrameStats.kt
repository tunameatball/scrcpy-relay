package io.github.tunameatball.scrcpyrelay.stats

import java.util.ArrayDeque

/**
 * 렉이 어느 구간에서 생기는지 가르는 진단(최근 [windowNs] 창).
 *
 * - src: 서버 pts 간격(캡처 시각). 화면 주기(60Hz 면 16.7ms)의 1.5배를 넘으면 서버·인코더 쪽에서 프레임이 빠진 것.
 * - net: 도착 간격(패킷을 다 읽은 시각)과, 그것과 pts 간격의 차이(지터 = 전송 구간 흔들림). 큰 패킷(IDR)은 따로.
 * - out: 디코더 출력 간격, 입력→출력 지연(디코더 구간), 드롭(넣고 0.5초 안에 나오지 않은 프레임, 세션 누적).
 *
 * 시각은 모두 같은 단조 시계의 ns 로 받는다(앱은 elapsedRealtimeNanos). 스레드 둘(읽기, 디코더 출력)이 부르므로 묶는다.
 */
class FrameStats(
    private val windowNs: Long = 5_000_000_000L,
    /**
     * 기대하는 프레임 간격(설정 fps 에서). 이 2배를 넘는 src 간격을 센다(src_gap_n, 0.1.26 에서 server_drop 이름·1.5배를 바꿨다:
     * 30fps 설정은 Redroid 60fps 를 솎아 33·50ms 간격이 늘 생겨 12분에 451 로 나왔다 — 서버가 버린 프레임이 아니다).
     */
    @Volatile var frameIntervalMs: Double = 1000.0 / 60,
) {
    private class In(val atNs: Long, val ptsUs: Long, val srcMs: Double, val netMs: Double, val jitterMs: Double, val large: Boolean, val bytes: Int)
    private class Out(val atNs: Long, val outMs: Double, val latencyMs: Double)

    private val ins = ArrayDeque<In>()
    private val outs = ArrayDeque<Out>()
    private val arrivalByPts = HashMap<Long, Long>()
    private var lastPtsUs = -1L
    private var lastArrivalNs = -1L
    private var lastOutNs = -1L
    private var dropped = 0L

    /** 새 세션(회전·다시 연결)이면 간격 계산을 끊는다. */
    @Synchronized
    fun reset() {
        lastPtsUs = -1L; lastArrivalNs = -1L; lastOutNs = -1L
        arrivalByPts.clear()
        dropped = 0
    }

    /** 프레임 패킷(설정 패킷 제외)을 다 읽은 순간. [idr] 는 키프레임(SPS·IDR, Redroid 에선 약 50KB) 여부. */
    @Synchronized
    fun onPacket(ptsUs: Long, arrivalNs: Long, bytes: Int, idr: Boolean = false) {
        if (lastPtsUs >= 0 && ptsUs > lastPtsUs) {
            val src = (ptsUs - lastPtsUs) / 1000.0
            val net = (arrivalNs - lastArrivalNs) / 1e6
            ins.addLast(In(arrivalNs, ptsUs, src, net, Math.abs(net - src), idr, bytes))
        }
        lastPtsUs = ptsUs
        lastArrivalNs = arrivalNs
        arrivalByPts[ptsUs] = arrivalNs
        prune(arrivalNs)
    }

    /** 디코더가 그 pts 의 프레임을 내놓은 순간. */
    @Synchronized
    fun onOutput(ptsUs: Long, outNs: Long) {
        val arrival = arrivalByPts.remove(ptsUs)
        val outMs = if (lastOutNs >= 0) (outNs - lastOutNs) / 1e6 else Double.NaN
        lastOutNs = outNs
        outs.addLast(Out(outNs, outMs, if (arrival != null) (outNs - arrival) / 1e6 else Double.NaN))
        prune(outNs)
    }

    /** 최신 프레임만 표시하느라 버린 프레임: 드롭으로 세지 않게 기다림에서 뺀다. */
    @Synchronized
    fun onSkipped(ptsUs: Long) { arrivalByPts.remove(ptsUs) }

    private fun prune(nowNs: Long) {
        // 넣은 지 DROP_AFTER 가 지나도 나오지 않은 프레임은 드롭으로 친다.
        val it = arrivalByPts.entries.iterator()
        while (it.hasNext()) {
            if (nowNs - it.next().value > DROP_AFTER_NS) { it.remove(); dropped++ }
        }
        while (ins.isNotEmpty() && nowNs - ins.first.atNs > windowNs) ins.removeFirst()
        while (outs.isNotEmpty() && nowNs - outs.first.atNs > windowNs) outs.removeFirst()
    }

    data class Summary(
        val frames: Int,
        val srcAvg: Double, val srcP95: Double, val srcMax: Double, val srcGaps: Int,
        val netAvg: Double, val netP95: Double, val netMax: Double, val jitterP95: Double,
        val largeCount: Int, val largeExtraP95: Double,
        val outP95: Double, val outMax: Double, val latencyAvg: Double, val latencyP95: Double, val latencyMax: Double,
        val drops: Long,
    )

    @Synchronized
    fun summary(nowNs: Long): Summary {
        prune(nowNs)
        val src = ins.map { it.srcMs }
        val net = ins.map { it.netMs }
        val jitter = ins.map { it.jitterMs }
        // 키프레임(IDR)이 늦게 온 정도: 도착 간격 − pts 간격(음수면 0)
        val largeExtra = ins.filter { it.large }.map { maxOf(0.0, it.netMs - it.srcMs) }
        val out = outs.map { it.outMs }.filter { !it.isNaN() }
        val lat = outs.map { it.latencyMs }.filter { !it.isNaN() }
        return Summary(
            frames = ins.size,
            srcAvg = src.averageOrNaN(), srcP95 = p95(src), srcMax = src.maxOrNull() ?: Double.NaN,
            srcGaps = src.count { it > frameIntervalMs * SRC_GAP_FACTOR },
            netAvg = net.averageOrNaN(), netP95 = p95(net), netMax = net.maxOrNull() ?: Double.NaN, jitterP95 = p95(jitter),
            largeCount = largeExtra.size, largeExtraP95 = p95(largeExtra),
            outP95 = p95(out), outMax = out.maxOrNull() ?: Double.NaN,
            latencyAvg = lat.averageOrNaN(), latencyP95 = p95(lat), latencyMax = lat.maxOrNull() ?: Double.NaN,
            drops = dropped,
        )
    }

    companion object {
        private const val DROP_AFTER_NS = 500_000_000L
        const val SRC_GAP_FACTOR = 2.0

        fun p95(v: List<Double>): Double = Quantile.ofDoubles(v, 95)

        private fun List<Double>.averageOrNaN() = if (isEmpty()) Double.NaN else average()

        private fun f(v: Double, digits: Int = 1) = if (digits == 1) Fmt.d1(v) else if (v.isNaN()) "-" else "%.${digits}f".format(v)

        /** 정보 칩 글: [template] 은 R.string.info_stats(영어·한국어, 값 14개는 %1$s…%14$s). */
        fun format(template: String, s: Summary): String = String.format(template, *args(s))

        /** 정보 칩에 넣는 값 14개. 로그용 [format] 과 같은 순서·자릿수. */
        fun args(s: Summary): Array<Any> = arrayOf(
            f(s.srcAvg), f(s.srcP95), f(s.srcMax, 0), s.srcGaps.toString(),
            f(s.netP95), f(s.netMax, 0), f(s.jitterP95), s.largeCount.toString(), f(s.largeExtraP95, 0),
            f(s.outP95), f(s.outMax, 0), f(s.latencyP95), f(s.latencyMax, 0), s.drops.toString(),
        )

        /** 로그에 쓰는 글(화면 정보 칩은 [args] 와 R.string.info_stats). 단위 ms. */
        fun format(s: Summary): String =
            "src 평균 ${f(s.srcAvg)} · p95 ${f(s.srcP95)} · 최대 ${f(s.srcMax, 0)} · 긴 간격 ${s.srcGaps}\n" +
                "net p95 ${f(s.netP95)} · 최대 ${f(s.netMax, 0)} · 지터 p95 ${f(s.jitterP95)} · IDR ${s.largeCount}개 +${f(s.largeExtraP95, 0)}\n" +
                "out p95 ${f(s.outP95)} · 최대 ${f(s.outMax, 0)} · 지연 p95 ${f(s.latencyP95)} · 최대 ${f(s.latencyMax, 0)} · 드롭 ${s.drops}"
    }
}
