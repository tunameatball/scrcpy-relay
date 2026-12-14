package io.github.tunameatball.scrcpyrelay.scrcpy

/**
 * H.264 SPS 고치기(0.1.25, Moonlight 방식): VUI 의 bitstream_restriction 에 max_num_reorder_frames=0,
 * max_dec_frame_buffering=max_num_ref_frames 를 넣는다. 이 값이 없으면 디코더는 레벨 최대(수 프레임)만큼 출력을 쌓아 두고
 * 순서를 맞추느라 늦게 낸다(실기기 c2.qti 출력 지연 p95 53~90ms). Redroid 인코더는 B 프레임을 쓰지 않아 순서 바꿈이 없다.
 *
 * SPS 를 처음부터 읽으며 같은 비트를 그대로 옮겨 쓰고, VUI 의 끝(bitstream_restriction)만 바꾼다. VUI 가 없으면 새로 붙인다.
 * 에뮬레이션 방지 바이트(00 00 03)는 읽을 때 빼고 쓸 때 다시 넣는다. 모르는 꼴이면 예외를 던진다(부르는 쪽이 원래 SPS 를 쓴다).
 *
 * 0.1.25 부터 기본 꺼짐(sps_patch=off): Redroid 인코더 SPS 가 이미 reorder=0·max_dec_frame_buffering=1 이다. 인코더가 바뀌면
 * 다시 켜 볼 수 있게 남겨 둔다(시험 옵션 sps=on).
 */
object SpsPatch {
    /** 고친 결과. [nal] 은 NAL 헤더 바이트부터(시작 코드 없이). */
    class Result(val nal: ByteArray, val numRefFrames: Int, val hadVui: Boolean, val hadRestriction: Boolean,
                 val oldReorder: Int?, val oldMaxDecBuffering: Int?)

    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    /** [nal] 은 SPS NAL(헤더 바이트 0x67 등부터, 시작 코드 없이). */
    fun patch(nal: ByteArray): Result {
        require(nal.isNotEmpty() && (nal[0].toInt() and 0x1f) == H264.NAL_SPS) { "SPS 가 아님" }
        val r = BitReader(unescape(nal, 1))
        val w = BitWriter()
        w.u(8, r.u(8)) // profile_idc
        val profile = w.last
        w.u(8, r.u(8)) // constraint flags
        w.u(8, r.u(8)) // level_idc
        w.ue(r.ue()) // seq_parameter_set_id
        if (profile in HIGH_PROFILES) {
            val chroma = r.ue(); w.ue(chroma)
            if (chroma == 3) w.u(1, r.u(1))
            w.ue(r.ue()); w.ue(r.ue()) // bit depth luma/chroma
            w.u(1, r.u(1)) // qpprime_y_zero_transform_bypass_flag
            val scaling = r.u(1); w.u(1, scaling)
            if (scaling == 1) repeat(if (chroma != 3) 8 else 12) { i ->
                val present = r.u(1); w.u(1, present)
                if (present == 1) copyScalingList(r, w, if (i < 6) 16 else 64)
            }
        }
        w.ue(r.ue()) // log2_max_frame_num_minus4
        val pocType = r.ue(); w.ue(pocType)
        when (pocType) {
            0 -> w.ue(r.ue())
            1 -> {
                w.u(1, r.u(1)); w.se(r.se()); w.se(r.se())
                val n = r.ue(); w.ue(n)
                repeat(n) { w.se(r.se()) }
            }
        }
        val numRef = r.ue(); w.ue(numRef)
        w.u(1, r.u(1)) // gaps_in_frame_num_value_allowed_flag
        w.ue(r.ue()); w.ue(r.ue()) // 폭·높이
        val frameMbsOnly = r.u(1); w.u(1, frameMbsOnly)
        if (frameMbsOnly == 0) w.u(1, r.u(1))
        w.u(1, r.u(1)) // direct_8x8_inference_flag
        val crop = r.u(1); w.u(1, crop)
        if (crop == 1) repeat(4) { w.ue(r.ue()) }
        val vui = r.u(1)
        w.u(1, 1)
        var hadRestriction = false
        var oldReorder: Int? = null
        var oldBuf: Int? = null
        if (vui == 0) {
            repeat(5) { w.u(1, 0) } // aspect·overscan·signal·chroma_loc·timing 없음
            w.u(1, 0); w.u(1, 0) // nal·vcl hrd 없음
            w.u(1, 0) // pic_struct_present_flag
            writeRestriction(w, numRef, null)
        } else {
            val aspect = r.u(1); w.u(1, aspect)
            if (aspect == 1) {
                val idc = r.u(8); w.u(8, idc)
                if (idc == 255) { w.u(16, r.u(16)); w.u(16, r.u(16)) }
            }
            val overscan = r.u(1); w.u(1, overscan)
            if (overscan == 1) w.u(1, r.u(1))
            val signal = r.u(1); w.u(1, signal)
            if (signal == 1) {
                w.u(3, r.u(3)); w.u(1, r.u(1))
                val colour = r.u(1); w.u(1, colour)
                if (colour == 1) repeat(3) { w.u(8, r.u(8)) }
            }
            val chromaLoc = r.u(1); w.u(1, chromaLoc)
            if (chromaLoc == 1) { w.ue(r.ue()); w.ue(r.ue()) }
            val timing = r.u(1); w.u(1, timing)
            if (timing == 1) { w.u(32, r.u(32)); w.u(32, r.u(32)); w.u(1, r.u(1)) }
            val nalHrd = r.u(1); w.u(1, nalHrd)
            if (nalHrd == 1) copyHrd(r, w)
            val vclHrd = r.u(1); w.u(1, vclHrd)
            if (vclHrd == 1) copyHrd(r, w)
            if (nalHrd == 1 || vclHrd == 1) w.u(1, r.u(1)) // low_delay_hrd_flag
            w.u(1, r.u(1)) // pic_struct_present_flag
            if (r.u(1) == 1) {
                hadRestriction = true
                val mvOver = r.u(1)
                val bytesDenom = r.ue(); val bitsDenom = r.ue(); val mvH = r.ue(); val mvV = r.ue()
                oldReorder = r.ue(); oldBuf = r.ue()
                writeRestriction(w, numRef, intArrayOf(mvOver, bytesDenom, bitsDenom, mvH, mvV))
            } else {
                writeRestriction(w, numRef, null)
            }
        }
        w.trailing()
        return Result(byteArrayOf(nal[0]) + escape(w.toByteArray()), numRef, vui == 1, hadRestriction, oldReorder, oldBuf)
    }

    /** bitstream_restriction_flag=1 과 그 칸들. [keep] 은 원래 앞 다섯 값(없으면 흔한 기본값). */
    private fun writeRestriction(w: BitWriter, numRef: Int, keep: IntArray?) {
        w.u(1, 1)
        val k = keep ?: intArrayOf(1, 2, 1, 16, 16)
        w.u(1, k[0]); w.ue(k[1]); w.ue(k[2]); w.ue(k[3]); w.ue(k[4])
        w.ue(0) // max_num_reorder_frames
        w.ue(numRef) // max_dec_frame_buffering
    }

    private fun copyScalingList(r: BitReader, w: BitWriter, size: Int) {
        var last = 8; var next = 8
        for (j in 0 until size) {
            if (next != 0) {
                val delta = r.se(); w.se(delta)
                next = (last + delta + 256) % 256
            }
            last = if (next == 0) last else next
        }
    }

    private fun copyHrd(r: BitReader, w: BitWriter) {
        val cpb = r.ue(); w.ue(cpb)
        w.u(4, r.u(4)); w.u(4, r.u(4))
        repeat(cpb + 1) { w.ue(r.ue()); w.ue(r.ue()); w.u(1, r.u(1)) }
        repeat(4) { w.u(5, r.u(5)) }
    }

    /** 패킷(Annex-B) 안의 SPS 를 모두 고친 새 패킷. SPS 가 없으면 null. */
    fun patchPacket(data: ByteArray, patched: (ByteArray) -> ByteArray): ByteArray? {
        val nals = H264.split(data)
        if (nals.none { it.type == H264.NAL_SPS }) return null
        val out = java.io.ByteArrayOutputStream(data.size + 16)
        for (n in nals) {
            if (n.type != H264.NAL_SPS) { out.write(data, n.start, n.end - n.start); continue }
            val hdr = H264.headerAt(data, n.start)
            out.write(data, n.start, hdr - n.start) // 시작 코드
            // 끝의 0 바이트(다음 시작 코드의 앞 0 일 수 있음)는 SPS 본문이 아니다.
            var end = n.end
            while (end > hdr + 1 && data[end - 1] == 0.toByte()) end--
            out.write(patched(data.copyOfRange(hdr, end)))
            out.write(data, end, n.end - end)
        }
        return out.toByteArray()
    }

    /** 에뮬레이션 방지 바이트를 뺀 본문([from] 부터). */
    fun unescape(b: ByteArray, from: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(b.size)
        var zeros = 0
        for (i in from until b.size) {
            val v = b[i].toInt() and 0xff
            if (zeros >= 2 && v == 3) { zeros = 0; continue }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    /** 00 00 0x(x ≤ 3) 앞에 03 을 넣는다. */
    fun escape(b: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(b.size + 8)
        var zeros = 0
        for (x in b) {
            val v = x.toInt() and 0xff
            if (zeros >= 2 && v <= 3) { out.write(3); zeros = 0 }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    class BitReader(private val b: ByteArray) {
        private var pos = 0
        fun u(n: Int): Int {
            var v = 0L
            repeat(n) {
                if (pos >= b.size * 8) throw IllegalArgumentException("SPS 가 짧다")
                v = (v shl 1) or ((b[pos ushr 3].toInt() ushr (7 - (pos and 7))) and 1).toLong()
                pos++
            }
            return v.toInt()
        }
        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) { zeros++; require(zeros <= 31) { "ue 가 길다" } }
            return ((1L shl zeros) - 1 + u(zeros).toLong()).toInt()
        }
        fun se(): Int { val k = ue(); return if (k and 1 == 1) (k + 1) / 2 else -(k / 2) }
    }

    class BitWriter {
        private val out = java.io.ByteArrayOutputStream()
        private var cur = 0
        private var bits = 0
        var last = 0; private set
        fun u(n: Int, v: Int) {
            last = v
            for (i in n - 1 downTo 0) {
                cur = (cur shl 1) or ((v ushr i) and 1)
                bits++
                if (bits == 8) { out.write(cur); cur = 0; bits = 0 }
            }
        }
        fun ue(v: Int) {
            val x = v.toLong() + 1
            val len = 64 - java.lang.Long.numberOfLeadingZeros(x)
            repeat(len - 1) { u(1, 0) }
            for (i in len - 1 downTo 0) u(1, ((x ushr i) and 1).toInt())
            last = v
        }
        fun se(v: Int) = ue(if (v > 0) 2 * v - 1 else -2 * v)
        /** rbsp_trailing_bits: 1 하나와 바이트 끝까지 0. */
        fun trailing() { u(1, 1); while (bits != 0) u(1, 0) }
        fun toByteArray(): ByteArray = out.toByteArray()
    }
}
