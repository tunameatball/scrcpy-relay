package io.github.tunameatball.scrcpyrelay.stats

/**
 * 분위수 한 규칙(0.1.25 에서 모음): 정렬된 n 개에서 ⌊(n−1)·pct/100⌋ 번째. FrameStats·GapWindow·AudioPlayer 가
 * 같은 규칙을 따로 갖고 있었다. 정수로 셈해 부동소수 끝자리로 한 칸 밀리는 일이 없다.
 */
object Quantile {
    fun index(n: Int, pct: Int): Int = ((n - 1).toLong() * pct / 100).toInt()

    fun ofDoubles(v: List<Double>, pct: Int): Double = if (v.isEmpty()) Double.NaN else v.sorted()[index(v.size, pct)]

    fun ofInts(v: Collection<Int>, pct: Int): Int? = if (v.isEmpty()) null else v.sorted()[index(v.size, pct)]

    /** [a] 의 앞 [n] 칸이 이미 정렬돼 있을 때. */
    fun ofSorted(a: LongArray, n: Int, pct: Int): Long = a[index(n, pct)]
}

/**
 * 한 창(Stats 5초)의 표본. 고정 크기 고리라 넣을 때 할당이 없고, 넘치면 오래된 것부터 덮는다(셈·최댓값·[overAt] 넘은 수는
 * 덮인 것까지 센다). 꺼낼 때만 정렬한다. 두 스레드(넣기, 꺼내기)가 부르므로 묶는다.
 */
class Samples(capacity: Int = 1024, private val overAt: Long = Long.MAX_VALUE) {
    private val buf = LongArray(capacity)
    private val sorted = LongArray(capacity)
    private var next = 0
    private var held = 0
    private var count = 0L
    private var over = 0L
    private var max = Long.MIN_VALUE

    @Synchronized fun add(v: Long) {
        buf[next] = v
        next = (next + 1) % buf.size
        if (held < buf.size) held++
        count++
        if (v > overAt) over++
        if (v > max) max = v
    }

    /** n = 넣은 수, over = [overAt] 을 넘은 수. */
    class Snap(val n: Long, val p50: Long, val p95: Long, val max: Long, val over: Long)

    /** 이 창을 내고 비운다. 비었으면 null. */
    @Synchronized fun drain(): Snap? {
        if (count == 0L) return null
        System.arraycopy(buf, 0, sorted, 0, held)
        java.util.Arrays.sort(sorted, 0, held)
        val s = Snap(count, Quantile.ofSorted(sorted, held, 50), Quantile.ofSorted(sorted, held, 95), max, over)
        next = 0; held = 0; count = 0; over = 0; max = Long.MIN_VALUE
        return s
    }
}

/**
 * 최근 [window] 동안의 최솟값(어림): 반 창마다 칸을 넘기고 지금 칸과 앞 칸의 작은 쪽을 낸다. 그래서 창의 반~전부를 본다.
 * 할당이 없다. 도착 시각 − pts 의 기준(시계 차이·드리프트 지우기)에 쓴다. AvSync 에서 옮겨 왔다(0.1.25).
 */
class SlidingMin(private val window: Long) {
    private var cur = Long.MAX_VALUE
    private var prev = Long.MAX_VALUE
    private var since = Long.MIN_VALUE

    fun add(v: Long, now: Long) {
        if (since == Long.MIN_VALUE) since = now
        if (now - since >= window / 2) { prev = cur; cur = Long.MAX_VALUE; since = now }
        if (v < cur) cur = v
    }

    fun get(): Long? = minOf(cur, prev).takeIf { it != Long.MAX_VALUE }

    fun reset() { cur = Long.MAX_VALUE; prev = Long.MAX_VALUE; since = Long.MIN_VALUE }
}

/**
 * pts → 시각 짝 고리(고정 크기). 디코더에 넣은 시각을 기억했다가 표시 콜백(다른 스레드)이 pts 로 찾는다. 디코더 안에는 몇 프레임만
 * 머무르므로 [capacity] 개면 넉넉하다. 할당이 없다.
 */
class PtsTimes(capacity: Int = 128) {
    private val pts = LongArray(capacity) { Long.MIN_VALUE }
    private val at = LongArray(capacity)
    private var next = 0

    @Synchronized fun put(ptsUs: Long, atNs: Long) {
        pts[next] = ptsUs; at[next] = atNs
        next = (next + 1) % pts.size
    }

    /** 그 pts 를 넣은 시각. 없으면(넘쳐 덮였거나 모름) −1. 새것부터 찾는다. */
    @Synchronized fun find(ptsUs: Long): Long {
        var i = next
        repeat(pts.size) {
            i = if (i == 0) pts.size - 1 else i - 1
            if (pts[i] == ptsUs) return at[i]
        }
        return -1
    }

    @Synchronized fun clear() { pts.fill(Long.MIN_VALUE); next = 0 }
}

/** DeviceMonitor.brief 의 transport 에서 망 종류(VPN 아래 밑바탕): wifi·cell·eth·none·other. */
object NetKind {
    fun of(brief: String): String {
        val t = Regex("""(?:^|\s)transport=(\S+)""").find(brief)?.groupValues?.get(1) ?: return "none"
        val parts = t.split("+")
        return when {
            "wifi" in parts -> "wifi"
            parts.any { it.startsWith("cell") } -> "cell"
            parts.any { it.startsWith("eth") } -> "eth"
            t == "none" || t == "-" -> "none"
            else -> "other"
        }
    }
}

/** 로그 값 꼴: NaN·null 은 `-`. */
object Fmt {
    fun d1(v: Double): String = if (v.isNaN()) "-" else "%.1f".format(java.util.Locale.ROOT, v)
}
