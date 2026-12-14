package io.github.tunameatball.scrcpyrelay.relay

/**
 * 리드-솔로몬 GF(2^8), 다항식 0x11D, Backblaze 행렬(방데르몽드 × 위 data 행 역행렬) — 중계기의 klauspost/reedsolomon 기본과 같다
 * (protocol/vectors.json 으로 교차 확인, RelayProtocolTest). 데이터 샤드 뒤에 패리티 샤드가 온다.
 */
class ReedSolomon(val data: Int, val parity: Int) {
    val total = data + parity
    private val matrix: Array<IntArray>

    init {
        require(data in 1..255 && parity >= 0 && total <= 256)
        val vand = Array(total) { r -> IntArray(data) { c -> Gf.exp(r, c) } }
        val topInv = Gf.invert(Array(data) { vand[it].copyOf() })
        matrix = Gf.times(vand, topInv)
    }

    /** 데이터 샤드로 패리티 샤드를 채운다(같은 크기). */
    fun encode(shards: Array<ByteArray>) {
        val size = shards[0].size
        for (p in 0 until parity) {
            val out = shards[data + p]
            out.fill(0)
            for (j in 0 until data) mulAdd(matrix[data + p][j], shards[j], out, size)
        }
    }

    /**
     * 빠진 데이터 샤드(null)를 채운다. 있는 샤드가 data 개 이상이어야 한다. 되살린 데이터 샤드 수를 낸다.
     * 패리티 자리는 채우지 않는다.
     */
    fun reconstructData(shards: Array<ByteArray?>, size: Int): Int {
        val missing = (0 until data).filter { shards[it] == null }
        if (missing.isEmpty()) return 0
        val present = (0 until total).filter { shards[it] != null }.take(data)
        require(present.size == data) { "샤드가 모자란다: ${present.size}/$data" }
        val inv = Gf.invert(Array(data) { matrix[present[it]].copyOf() })
        for (m in missing) {
            val out = ByteArray(size)
            for (j in 0 until data) mulAdd(inv[m][j], shards[present[j]]!!, out, size)
            shards[m] = out
        }
        return missing.size
    }

    private fun mulAdd(c: Int, src: ByteArray, dst: ByteArray, size: Int) {
        if (c == 0) return
        val t = Gf.MUL[c]
        for (k in 0 until size) dst[k] = (dst[k].toInt() xor t[src[k].toInt() and 0xff].toInt()).toByte()
    }
}

/** GF(2^8) 셈(Backblaze JavaReedSolomon 의 Galois 와 같다). */
internal object Gf {
    private val LOG = IntArray(256)
    private val EXP = IntArray(512)
    /** MUL[a][b] = a·b (64KiB 표, 디코드가 바이트마다 표 하나만 본다). */
    val MUL: Array<ByteArray>

    init {
        var x = 1
        for (i in 0 until 255) {
            EXP[i] = x; LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) EXP[i] = EXP[i - 255]
        MUL = Array(256) { a -> ByteArray(256) { b -> mul(a, b).toByte() } }
    }

    fun mul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]

    fun div(a: Int, b: Int): Int {
        require(b != 0)
        if (a == 0) return 0
        return EXP[(LOG[a] - LOG[b] + 255) % 255]
    }

    /** a^n (0^0 = 1, Backblaze 와 같다). */
    fun exp(a: Int, n: Int): Int = when {
        n == 0 -> 1
        a == 0 -> 0
        else -> EXP[(LOG[a] * n) % 255]
    }

    fun times(a: Array<IntArray>, b: Array<IntArray>): Array<IntArray> =
        Array(a.size) { r -> IntArray(b[0].size) { c -> var v = 0; for (k in b.indices) v = v xor mul(a[r][k], b[k][c]); v } }

    /** 가우스-요르단 역행렬. 특이하면 예외. */
    fun invert(m: Array<IntArray>): Array<IntArray> {
        val n = m.size
        val w = Array(n) { r -> IntArray(2 * n) { c -> if (c < n) m[r][c] else if (c - n == r) 1 else 0 } }
        for (r in 0 until n) {
            if (w[r][r] == 0) {
                val swap = (r + 1 until n).firstOrNull { w[it][r] != 0 } ?: error("특이 행렬")
                val t = w[r]; w[r] = w[swap]; w[swap] = t
            }
            if (w[r][r] != 1) {
                val s = div(1, w[r][r])
                for (c in 0 until 2 * n) w[r][c] = mul(w[r][c], s)
            }
            for (o in 0 until n) {
                if (o == r || w[o][r] == 0) continue
                val s = w[o][r]
                for (c in 0 until 2 * n) w[o][c] = w[o][c] xor mul(s, w[r][c])
            }
        }
        return Array(n) { r -> IntArray(n) { c -> w[r][n + c] } }
    }
}
