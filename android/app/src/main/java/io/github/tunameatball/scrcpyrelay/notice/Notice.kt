package io.github.tunameatball.scrcpyrelay.notice

import android.content.SharedPreferences
import io.github.tunameatball.scrcpyrelay.R

/** 보는 화면 위쪽에 잠깐 뜨는 상태 알림. [key] 는 로그에 남는 이름, [warn] 이면 노란 점을 붙인다. */
enum class Notice(val key: String, val text: Int, val warn: Boolean = false) {
    LAG_NET("lag_net", R.string.notice_lag_net, warn = true),
    LAG("lag", R.string.notice_lag, warn = true),
    RECONNECTED("reconnected", R.string.notice_reconnected),
    SETTINGS("settings", R.string.notice_settings),
    CODEC("codec", R.string.notice_codec),
}

/** 한 번에 하나만: 연결 알림이 떠 있으면 밀림 알림은 버리고(쌓아 두지 않는다), 밀림 알림은 1분에 한 번까지. 안드로이드 없이 시험한다(NoticeTest). */
class NoticeGate {
    private var linkUntil = 0L
    private var lagAt = -LAG_EVERY_MS

    fun allow(n: Notice, holdMs: Long, nowMs: Long): Boolean {
        if (!n.warn) { linkUntil = nowMs + holdMs; return true }
        if (nowMs < linkUntil || nowMs - lagAt < LAG_EVERY_MS) return false
        lagAt = nowMs
        return true
    }

    companion object { const val LAG_EVERY_MS = 60_000L }
}

/** 다시 붙은 뒤 무엇을 알릴지. 안드로이드 없이 시험한다(NoticeTest). */
object AfterReconnect {
    /** 다시 붙은 까닭: 사용자가 바꿨거나 화면을 떠났다 옴 · 끊김 · 중계기가 설정을 바꾸느라 닫음(settings_changed). */
    enum class Why { OURS, LOST, SHARED }

    data class Seen(val fps: Int, val kbps: Int, val h265: Boolean) {
        /** 알림에 보이는 코덱 이름(로그의 h264·h265 가 아니라 설정 화면과 같은 꼴). */
        val codec get() = if (h265) "H.265" else "H.264"
    }

    /** [before] 는 이 화면에서 지난번에 보던 것(처음이면 null). */
    fun pick(why: Why, before: Seen?, now: Seen): Notice? = when {
        before == null || why == Why.OURS -> null
        before.h265 != now.h265 -> Notice.CODEC
        why == Why.SHARED && before != now -> Notice.SETTINGS
        else -> Notice.RECONNECTED
    }
}

/** "상태 알림 보이기"(기본 켬, 이 기기에만). */
object NoticePref {
    const val KEY = "status_notice"
    fun on(p: SharedPreferences) = p.getBoolean(KEY, true)
    fun set(p: SharedPreferences, on: Boolean) = p.edit().putBoolean(KEY, on).apply()
}
