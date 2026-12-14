package io.github.tunameatball.scrcpyrelay

/**
 * 지연 줄이기 옵션(0.1.25, TCP 는 그대로). 세션마다 실제로 켜진 것을 `Session opts` 한 줄로 남긴다.
 * 시험 때는 같은 빌드에서 `--es debug_latency "enc=off;render=immediate;sps=off;rate=off;transport=tcp-adb;relay=10.0.2.2:27200"` 로
 * 하나씩 바꾼다(다시 연결한다).
 *
 * - [encOptions]: scrcpy `video_codec_options`(서버 인코더 MediaFormat 키). 빈 글이면 넣지 않는다. 서버가 이 옵션으로 첫 화면을
 *   못 내면 이 화면이 끝날 때까지 옵션 없이 다시 붙는다(`Session enc_opts_fallback`). 기본은 빈 글: OMX.redroid.h264.encoder 는
 *   bitrate-mode·max-bframes·intra-refresh-period·i-frame-interval 을 받고도 모두 무시했다(실측: 키프레임 2.5초 고정).
 * - [renderLatest]: 디코더 출력 큐를 끝까지 비우고 마지막 프레임만 `releaseOutputBuffer(idx, System.nanoTime())` 로 낸다
 *   (앞의 것은 render=false). 늦게 몰려온 프레임이 화면 큐에 쌓이지 않는다. 끄면 나오는 대로 모두 render=true(0.1.24 까지).
 * - [spsPatch]: SPS 의 VUI 에 max_num_reorder_frames=0·max_dec_frame_buffering=num_ref_frames([io.github.tunameatball.scrcpyrelay.scrcpy.SpsPatch]).
 *   기본 끔: Redroid 인코더 SPS 는 이미 reorder 0·버퍼 1 을 적어 보내 패치해도 바이트가 같다(실측). 인코더가 바뀌면 켠다.
 * - [qtiRate]: 퀄컴 디코더에 KEY_PRIORITY 대신 KEY_OPERATING_RATE=Short.MAX_VALUE(Moonlight: 둘을 같이 넣으면 일부 기기 디코더가 죽는다).
 */
data class LatencyOpts(
    val encOptions: String = DEFAULT_ENC_OPTIONS,
    val renderLatest: Boolean = true,
    val spsPatch: Boolean = false,
    val qtiRate: Boolean = true,
    /** 시험용: 고른 방식 대신 이 길로(tcp-adb·tcp-relay·udp). null 이면 사용자가 고른 것. */
    val transport: String? = null,
    /** 시험용: 중계기 주소(host:port). null 이면 서버 주소의 27200(에뮬레이터 → 개발 PC 중계기는 10.0.2.2:27200). */
    val relay: String? = null,
    /** 디코더를 서버 띄우기와 나란히 지난 크기로 미리 만든다(0.5.1, 시험용 끄기 pre=off). */
    val preDecoder: Boolean = true,
) {
    /** 이 세션에 쓸 옵션(인코더 옵션이 실패한 뒤면 빈 글). */
    fun withoutEnc() = copy(encOptions = "")

    companion object {
        /** 시험으로 효과를 본 인코더 옵션만 넣는다(README 0.1.25 기록). */
        const val DEFAULT_ENC_OPTIONS = ""

        /** `enc=…;render=latest|immediate;sps=on|off;rate=on|off` — 적힌 것만 바꾼다. enc=off 는 빈 글. */
        fun parseDebug(base: LatencyOpts, spec: String): LatencyOpts {
            var o = base
            for (part in spec.split(";").map { it.trim() }.filter { it.isNotEmpty() }) {
                val k = part.substringBefore("=").trim()
                val v = part.substringAfter("=", "").trim()
                o = when (k) {
                    "enc" -> o.copy(encOptions = when (v) { "off" -> ""; "default" -> DEFAULT_ENC_OPTIONS; else -> v })
                    "render" -> o.copy(renderLatest = v != "immediate")
                    "sps" -> o.copy(spsPatch = v != "off")
                    "rate" -> o.copy(qtiRate = v != "off")
                    "transport" -> o.copy(transport = v.ifEmpty { null })
                    "relay" -> o.copy(relay = v.ifEmpty { null })
                    "pre" -> o.copy(preDecoder = v != "off")
                    else -> o
                }
            }
            return o
        }
    }
}

/**
 * 디코더 configure 옵션 사다리(Moonlight 방식): 실패하면 위험한 것부터 하나씩 빼고 다시 한다.
 * 퀄컴: 벤더 저지연 키 → operating-rate(또는 priority) → KEY_LOW_LATENCY 순으로 뺀다.
 */
object DecoderLadder {
    const val LOW_LATENCY = "low_latency"
    const val QTI_VENDOR = "qti_vendor"
    const val OPERATING_RATE = "operating_rate"
    const val PRIORITY = "priority"

    fun steps(qti: Boolean, qtiRate: Boolean): List<List<String>> {
        val full = buildList {
            add(LOW_LATENCY)
            if (qti) add(QTI_VENDOR)
            add(if (qti && qtiRate) OPERATING_RATE else PRIORITY)
        }
        val out = mutableListOf(full)
        for (drop in listOf(QTI_VENDOR, OPERATING_RATE, PRIORITY, LOW_LATENCY)) {
            val last = out.last()
            if (drop in last) out += last - drop
        }
        return out
    }

    /** avc 디코더 이름들 중 저지연 변형(`….low_latency`)이 있으면 그것. 없으면 null(기본 디코더). */
    fun preferLowLatency(names: List<String>): String? = names.firstOrNull { it.endsWith(".low_latency") || it.endsWith(".low-latency") }
}
