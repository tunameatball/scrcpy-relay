package io.github.tunameatball.scrcpyrelay.stats

/** 최근 [windowNs] 의 영상 패킷 도착(시각·크기). Stall detail 에서 "안 왔다 / 몰려 왔다 / 디코더가 막혔다" 를 가르려고. */
class PacketHistory(private val windowNs: Long = 2_000_000_000L) {
    private val times = ArrayDeque<Long>()
    private val sizes = ArrayDeque<Int>()

    @Synchronized fun add(atNs: Long, bytes: Int) {
        times.addLast(atNs); sizes.addLast(bytes)
        while (times.isNotEmpty() && atNs - times.first() > windowNs) { times.removeFirst(); sizes.removeFirst() }
    }

    data class Window(val count: Int, val bytes: Long, val maxGapMs: Long, val topGapsMs: List<Long>)

    /** [nowNs] 기준 창. 마지막 패킷부터 지금까지도 간격 하나로 친다(안 오는 중인 것도 보이게). */
    @Synchronized fun window(nowNs: Long): Window {
        val ts = times.filter { nowNs - it <= windowNs }
        val bytes = times.zip(sizes).filter { nowNs - it.first <= windowNs }.sumOf { it.second.toLong() }
        val gaps = ts.zipWithNext { a, b -> (b - a) / 1_000_000 }.toMutableList()
        ts.lastOrNull()?.let { gaps += (nowNs - it) / 1_000_000 }
        val top = gaps.sortedDescending().take(5)
        return Window(ts.size, bytes, top.firstOrNull() ?: 0, top)
    }
}

/** ms 값 분포(1ms 칸, 2000ms 넘는 것은 마지막 칸) — 긴 세션에도 메모리가 일정하고 넣을 때 할당이 없다. 화면 프레임 간격·도착 지연·표시 지연에 쓴다. */
class MsHistogram(private val maxMs: Int = 2_000) {
    private val bins = IntArray(maxMs + 1)
    private var n = 0L
    private var max = 0L

    @Synchronized fun add(ms: Long) {
        bins[ms.coerceIn(0, maxMs.toLong()).toInt()]++
        n++
        if (ms > max) max = ms
    }

    @Synchronized fun count(): Long = n

    /** [ms] 를 넘은 수(마지막 칸은 [maxMs] 이상 모두). */
    @Synchronized fun countOver(ms: Long): Long {
        var c = 0L
        for (i in (ms + 1).coerceAtLeast(0).toInt()..maxMs) c += bins[i]
        return c
    }

    /** (p50, p95, max). 비었으면 null. */
    @Synchronized fun summary(): Triple<Long, Long, Long>? {
        if (n == 0L) return null
        fun pct(p: Double): Long {
            val target = kotlin.math.ceil(n * p).toLong().coerceAtLeast(1)
            var acc = 0L
            for (i in bins.indices) { acc += bins[i]; if (acc >= target) return i.toLong() }
            return maxMs.toLong()
        }
        return Triple(pct(0.50), pct(0.95), max)
    }
}

/** 세션 동안의 신호 세기(평균·최솟값). */
class MinAvg {
    private var sum = 0L
    private var n = 0
    private var min = Int.MAX_VALUE

    @Synchronized fun add(v: Int) { sum += v; n++; if (v < min) min = v }
    @Synchronized fun text(): String = if (n == 0) "-" else "avg=${sum / n} min=$min n=$n"
}
