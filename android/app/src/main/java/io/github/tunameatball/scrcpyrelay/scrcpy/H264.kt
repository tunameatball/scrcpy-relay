package io.github.tunameatball.scrcpyrelay.scrcpy

/**
 * Annex-B H.264 의 NAL 단위 나누기.
 * Redroid 인코더(OMX.redroid.h264.encoder)는 CONFIG·키프레임 플래그를 세우지 않고, SPS·PPS 를 IDR 과 같은 패킷에
 * 넣어 보낸다(NAL [7, 8, 6, 5]). 그래서 플래그 대신 NAL 종류를 보고 판단한다.
 */
object H264 {
    const val NAL_IDR = 5
    const val NAL_SPS = 7
    const val NAL_PPS = 8

    /** 각 NAL 의 (종류, 시작 코드를 포함한 시작 위치, 끝 위치). */
    data class Nal(val type: Int, val start: Int, val end: Int)

    fun split(d: ByteArray, typeOf: (Byte) -> Int = { it.toInt() and 0x1f }): List<Nal> {
        val starts = mutableListOf<Pair<Int, Int>>() // (시작 코드 위치, NAL 헤더 위치)
        var i = 0
        while (i + 3 <= d.size - 1) {
            if (d[i] == 0.toByte() && d[i + 1] == 0.toByte()) {
                if (d[i + 2] == 1.toByte()) {
                    starts += i to i + 3; i += 3; continue
                }
                if (i + 3 < d.size && d[i + 2] == 0.toByte() && d[i + 3] == 1.toByte()) {
                    starts += i to i + 4; i += 4; continue
                }
            }
            i++
        }
        return starts.mapIndexed { k, (sc, hdr) ->
            val end = if (k + 1 < starts.size) starts[k + 1].first else d.size
            Nal(typeOf(d[hdr]), sc, end)
        }.filter { it.end > it.start }
    }

    /** 시작 코드(3·4바이트)가 [sc] 에서 시작할 때 NAL 헤더 위치. */
    fun headerAt(d: ByteArray, sc: Int): Int = if (d[sc + 2] == 1.toByte()) sc + 3 else sc + 4

    fun hasType(d: ByteArray, type: Int): Boolean = any(d) { (it.toInt() and 0x1f) == type }

    /** 머리의 첫 바이트가 [pred] 인 NAL 이 있는지. 패킷마다 부르므로 목록을 만들지 않고 훑는다([split] 과 같은 시작 코드 규칙). */
    fun any(d: ByteArray, pred: (Byte) -> Boolean): Boolean {
        var i = 0
        while (i + 3 <= d.size - 1) {
            if (d[i] == 0.toByte() && d[i + 1] == 0.toByte()) {
                if (d[i + 2] == 1.toByte()) {
                    if (pred(d[i + 3])) return true
                    i += 3; continue
                }
                if (i + 4 < d.size && d[i + 2] == 0.toByte() && d[i + 3] == 1.toByte()) {
                    if (pred(d[i + 4])) return true
                    i += 4; continue
                }
            }
            i++
        }
        return false
    }

    /** SPS, PPS 를 시작 코드째로 꺼낸다(MediaFormat csd-0, csd-1). 없으면 null. */
    fun parameterSets(d: ByteArray): Pair<ByteArray, ByteArray>? {
        val nals = split(d)
        val sps = nals.firstOrNull { it.type == NAL_SPS } ?: return null
        val pps = nals.firstOrNull { it.type == NAL_PPS } ?: return null
        return d.copyOfRange(sps.start, sps.end) to d.copyOfRange(pps.start, pps.end)
    }
}
