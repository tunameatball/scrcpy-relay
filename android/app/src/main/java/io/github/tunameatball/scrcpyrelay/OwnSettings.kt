package io.github.tunameatball.scrcpyrelay

import android.content.SharedPreferences
import io.github.tunameatball.scrcpyrelay.relay.RelayProtocol
import io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec

/**
 * 이 기기의 설정과 지금 걸린 설정(PROTOCOL.md "Whose settings are used" 의 시청자 쪽, 공용 표 protocol/own_vectors.json — 웹 own.ts 와 같다).
 * **기억**(mem)은 사용자가 고를 때만 바뀐다(0.2.x 중계기에서만 붙을 때 프레임 수를 서버 값에 맞춘다). **걸린 값**([State.live])은 마지막 OK 의 값이다.
 * 사용자가 연 연결은 기억을, 저절로 되붙기는 걸린 값을 싣는다. 판단은 안드로이드 없이 시험한다(OwnSettingsTest).
 */
object OwnSettings {
    const val KEY_FPS = "max_fps"
    const val KEY_KBPS = "bitrate_kbps"
    const val KEY_CODEC = "codec_pref"
    /** 고르는 값(kbps). 0 = 자동(중계기에 정해 둔 값). */
    val RATES = listOf(0, 4000, 8000, 15000, 25000)
    /** 보기 화면을 떠났다 이보다 늦게 돌아오면 새로 연 것으로 본다(중계기가 공유 서버를 두는 시간의 기본, SHARED_IDLE_S 60초). */
    const val AWAY_MS = 60_000L

    /** [codec] 은 RelayProtocol.PREF_*: 0 = 자동, 1 = H.264. */
    data class Vals(val fps: Int, val kbps: Int, val codec: Int = RelayProtocol.PREF_AUTO)

    /** 비트레이트 칸: 고를 수 있음 · 인코더가 무시함 · 0.2.x 중계기. */
    enum class Rate { OK, IGNORED, OLD }

    /** [other] 는 다른 기기의 설정을 따르는 중(pick=follow·recent_change), [nowKbps] 는 떠 있는 서버의 비트레이트(모르면 0).
     * [h265] 는 지금 H.265 인지, [avail] 은 안드로이드 쪽이 H.265 를 낼 수 있는지, [fell] 은 쓸 수 없어 H.264 로 내려왔는지. */
    data class State(val live: Vals? = null, val other: Boolean = false, val rate: Rate = Rate.OK, val nowKbps: Int = 0,
                     val h265: Boolean = false, val avail: Boolean = true, val fell: Boolean = false) {
        fun toSend(mem: Vals): Vals = live ?: mem
        fun shown(mem: Vals): Vals = live?.copy(kbps = if (mem.kbps == 0) 0 else live.kbps,
            codec = if (mem.codec != 0 && live.codec == RelayProtocol.PREF_H264) RelayProtocol.PREF_H264 else 0) ?: mem
        /** 사용자가 골랐다: 걸린 값에서 그 값만 바꿔 싣는다. */
        fun changed(f: (Vals) -> Vals): State = if (live == null) this else copy(live = f(live))
        /** 다른 기기의 설정이 내 것과 다르다. 자동은 바람이 없다는 뜻이라 비트레이트·코덱의 자동은 세지 않는다. */
        fun follows(mem: Vals): Boolean = other && live != null &&
            (live.fps != mem.fps || (rate == Rate.OK && mem.kbps != 0 && nowKbps != mem.kbps) || (mem.codec == RelayProtocol.PREF_H264 && h265))
    }

    fun onOk(mem: Vals, sent: Vals, fps: Int, a: RelayProtocol.Applied?, video: VideoCodec = VideoCodec.H264): State {
        if (a == null) return State(rate = Rate.OLD) // 0.2.x: 늘 기억을 싣고 보인다
        val mine = a.pick == RelayProtocol.PICK_OWN || a.pick == RelayProtocol.PICK_APPLY
        val kbps = if (!a.capSupported) mem.kbps else if (mine) sent.kbps else a.bitrateKbps
        val h265 = video == VideoCodec.H265
        // 지금 H.264 면 "H.264" 라는 바람은 이미 이루어졌다
        val codec = if (mine) sent.codec else if (h265 || mem.codec == 0) a.codecPref else mem.codec
        return State(Vals(if (fps == 30) 30 else 60, kbps, codec), !mine,
            if (a.capSupported) Rate.OK else Rate.IGNORED, if (a.capSupported) a.bitrateKbps else 0,
            h265, a.codecAvail and RelayProtocol.CODEC_BIT_H265 != 0, a.codecWhy == RelayProtocol.WHY_FALLBACK)
    }

    fun mem(p: SharedPreferences) = Vals(if (p.getInt(KEY_FPS, 60) == 30) 30 else 60, p.getInt(KEY_KBPS, 0).let { if (it in RATES) it else 0 },
        if (p.getInt(KEY_CODEC, 0) == RelayProtocol.PREF_H264) RelayProtocol.PREF_H264 else 0)

    /** "8" · "7.5". */
    fun mbps(kbps: Int): String = ((kbps + 50) / 100).let { if (it % 10 == 0) "${it / 10}" else "${it / 10}.${it % 10}" }
}
