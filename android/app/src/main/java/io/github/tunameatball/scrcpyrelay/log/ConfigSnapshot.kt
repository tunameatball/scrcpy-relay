package io.github.tunameatball.scrcpyrelay.log

/**
 * 보기 화면을 열 때 설정 한 줄: `Config snapshot fps= transport= audio= codec= gain= compose= ime_on= vpn_auto=
 * info= log_upload= triple_menu= bitrate_kbps= codec_pref=`. 설정을 바꿀 때의 줄(`Config …_changed`)은 따로 있고, 이 줄은 그 사이 상태를 한눈에 보려고 둔다.
 * 칸 차례는 고정, 뒤에만 더한다. 안드로이드 없이 시험한다(ConfigSnapshotTest).
 */
object ConfigSnapshot {
    data class Values(
        val fps: Int,
        /** 사용자가 고른 연결 방식(udp|tcp). */
        val transport: String,
        val audioOn: Boolean,
        /** 소리 압축(raw|flac|opus). */
        val codec: String,
        /** 앱 소리 크기 퍼센트. */
        val gainPct: Int,
        /** 조합 보이기(③). */
        val compose: Boolean,
        /** Redroid 화면 키보드 want(마지막으로 받은 값, 모르면 null). */
        val imeOn: Boolean?,
        val vpnAuto: Boolean,
        /** 정보 칸이 보이는지. */
        val info: Boolean,
        /** 진단 로그를 중계기로 보내기(설정, 기본 끔). */
        val logUpload: Boolean,
        /** 세 손가락 메뉴(설정, 기본 켬). */
        val tripleMenu: Boolean = true,
        /** 비트레이트(설정, 0 = 자동). */
        val bitrateKbps: Int = 0,
        /** 영상 코덱(설정, 0 = 자동 · 1 = H.264). */
        val codecPref: Int = 0,
    )

    private fun onOff(b: Boolean) = if (b) "on" else "off"

    fun line(v: Values): String =
        "snapshot fps=${v.fps} transport=${v.transport} audio=${onOff(v.audioOn)} codec=${v.codec} gain=${v.gainPct} compose=${onOff(v.compose)} " +
            "ime_on=${v.imeOn?.let(::onOff) ?: "-"} vpn_auto=${onOff(v.vpnAuto)} info=${onOff(v.info)} log_upload=${onOff(v.logUpload)} triple_menu=${onOff(v.tripleMenu)} bitrate_kbps=${v.bitrateKbps} codec_pref=${v.codecPref}"
}
