package io.github.tunameatball.scrcpyrelay.scrcpy

/**
 * 영상 코덱. attach OK 의 videoCodec 으로 정해지고 한 연결 동안 바뀌지 않는다(바뀌면 중계기가 연결을 닫아 다시 붙게 한다).
 * 키 플래그를 세우지 않는 인코더가 있어 NAL 종류로도 키를 안다. H.264: 종류 `b0 & 0x1f`, 키는 IDR(5), csd-0 = SPS, csd-1 = PPS.
 * H.265: 종류 `(b0 >> 1) & 0x3f`, 키는 IRAP(16~21), csd-0 = VPS+SPS+PPS.
 */
enum class VideoCodec(val id: Int, val label: String, val mime: String, val bit: Int) {
    H264(0x68323634, "h264", "video/avc", 1) {
        override fun type(b0: Byte) = b0.toInt() and 0x1f
        override fun isKey(t: Int) = t == io.github.tunameatball.scrcpyrelay.scrcpy.H264.NAL_IDR
        override fun isSps(t: Int) = t == io.github.tunameatball.scrcpyrelay.scrcpy.H264.NAL_SPS
        override fun csd(d: ByteArray) = io.github.tunameatball.scrcpyrelay.scrcpy.H264.parameterSets(d)?.toList()
    },
    H265(0x68323635, "h265", "video/hevc", 2) {
        override fun type(b0: Byte) = (b0.toInt() shr 1) and 0x3f
        override fun isKey(t: Int) = t in 16..21
        override fun isSps(t: Int) = t == 33
        override fun csd(d: ByteArray): List<ByteArray>? {
            val nals = io.github.tunameatball.scrcpyrelay.scrcpy.H264.split(d, ::type)
            val sets = listOf(32, 33, 34).map { t -> nals.firstOrNull { it.type == t } ?: return null }
            return listOf(sets.map { d.copyOfRange(it.start, it.end) }.reduce { a, b -> a + b })
        }
    };

    /** NAL 머리의 첫 바이트로 종류. */
    protected abstract fun type(b0: Byte): Int
    protected abstract fun isKey(t: Int): Boolean
    protected abstract fun isSps(t: Int): Boolean
    /** MediaFormat 의 csd-0, csd-1 …(시작 코드째). 설정 NAL 이 다 있지 않으면 null. */
    abstract fun csd(d: ByteArray): List<ByteArray>?

    fun hasKey(d: ByteArray): Boolean = io.github.tunameatball.scrcpyrelay.scrcpy.H264.any(d) { isKey(type(it)) }
    fun hasSps(d: ByteArray): Boolean = io.github.tunameatball.scrcpyrelay.scrcpy.H264.any(d) { isSps(type(it)) }

    companion object {
        fun of(id: Int): VideoCodec? = entries.firstOrNull { it.id == id }
    }
}
