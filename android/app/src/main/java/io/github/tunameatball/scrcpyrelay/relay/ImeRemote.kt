package io.github.tunameatball.scrcpyrelay.relay

import android.content.Context
import io.github.tunameatball.scrcpyrelay.log.AppLog

/**
 * Redroid 화면 키보드(AOSP LatinIME) 켜기·끄기(1.0.2, protocol/PROTOCOL.md "화면 키보드"). 기본 끔, 문제가 생기면 손으로 켠다.
 * 중계기가 IME_STATE 로 알려 준 상태를 들고, 화면(보기 설정 시트·설정 화면)이 IME_SET 을 보낸다. 접속 중(IME_STATE 를 받은 뒤)에만 바꿀 수 있다.
 * 여러 시청자가 함께 보면 누가 바꿔도 중계기가 모두에게 알린다.
 */
object ImeRemote {
    /** [on]: 실제 상태(null = 중계기도 모름), [wantOn]: 중계기가 지키는 상태, [by]: 마지막으로 바꾼 쪽, [err]: 마지막 일의 오류(- 면 없음). */
    data class State(val on: Boolean?, val wantOn: Boolean, val by: String, val err: String)

    /** IME_STATE 한 줄(`state=on|off|unknown want=on|off by=… err=…`). 꼴이 틀리면 null. 모르는 칸은 넘긴다. */
    fun parse(line: String): State? {
        val kv = line.trim().split(' ').mapNotNull { it.split('=', limit = 2).takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()
        val on = when (kv["state"]) { "on" -> true; "off" -> false; "unknown" -> null; else -> return null }
        val want = when (kv["want"]) { "on" -> true; "off" -> false; else -> return null }
        return State(on, want, kv["by"] ?: "-", kv["err"] ?: "-")
    }

    /** 지금 접속의 상태. 접속 전·끊긴 뒤는 null(바꿀 수 없다). */
    @Volatile var state: State? = null; private set
    /** 보이는 화면 하나가 건다(시트가 열릴 때·설정 화면 onResume). 일하는 스레드에서 부를 수 있다. */
    @Volatile var onChange: (() -> Unit)? = null

    @Volatile private var owner: Any? = null
    @Volatile private var sender: ((Boolean) -> Unit)? = null
    /** 원격 입력기 길: 중계기가 IME_INFO `ime=up` 을 알렸다. 붙어 있으면 키보드 글·편집 키는 IME_EDIT 로 간다. */
    @Volatile var linkUp = false; private set
    @Volatile private var editSender: ((ByteArray) -> Unit)? = null
    private var prefs: android.content.SharedPreferences? = null

    const val KEY_LAST = "ime_last_on"

    fun init(ctx: Context) { prefs = ctx.getSharedPreferences("main", Context.MODE_PRIVATE) }

    /** 마지막으로 받은 원하는 상태(want, 설정 화면이 접속 전에 보인다). 모르면 null. */
    fun lastKnown(): Boolean? = prefs?.takeIf { it.contains(KEY_LAST) }?.getBoolean(KEY_LAST, false)

    /** 조작 연결이 열렸다(OK 뒤). [send] 는 IME_SET 을 쓴다(네트워크라 일하는 스레드에서 부른다). */
    fun attach(owner: Any, send: (Boolean) -> Unit, sendEdit: ((ByteArray) -> Unit)? = null) {
        this.owner = owner; sender = send; state = null; editSender = sendEdit; linkUp = false; focus = null
    }

    /** 앱 입력칸 포커스(IME_INFO 의 focus·show·kind·action·sid). 입력기 길이 down 이면 null. */
    @Volatile var focus: io.github.tunameatball.scrcpyrelay.input.AutoKeyboard.Focus? = null; private set
    /** 보기 화면이 건다(onStart~onStop). IME_INFO 가 올 때마다 읽는 스레드에서 부른다. */
    @Volatile var onInfo: ((io.github.tunameatball.scrcpyrelay.input.AutoKeyboard.Focus?) -> Unit)? = null

    /** IME_INFO 한 줄(`ime=up|down focus= show= kind= action= sid=`, 모르는 칸은 넘긴다). */
    fun info(owner: Any, line: String) {
        if (this.owner !== owner) return
        val up = line.trim().split(' ').any { it == "ime=up" }
        if (up != linkUp) AppLog.i("Ime", "link ${if (up) "up" else "down"}")
        linkUp = up
        val f = io.github.tunameatball.scrcpyrelay.input.AutoKeyboard.parse(line)
        if (f != focus) AppLog.i("Ime", "focus ${f?.let { "focus=${if (it.focus) 1 else 0} show=${if (it.show) 1 else 0} kind=${it.kind} sid=${it.sid}" } ?: "none"}")
        focus = f
        onInfo?.invoke(f)
    }

    /** IME_EDIT 하나(글이 든다: 로그에 남기지 않는다). 붙어 있지 않으면 false — 부르는 쪽이 예전 길로 보낸다. 부르는 스레드에서 쓴다. */
    fun sendEdit(p: ByteArray): Boolean {
        val s = editSender ?: return false
        if (!linkUp) return false
        return runCatching { s(p) }.isSuccess
    }

    /** 그 연결이 닫혔다. 다른 연결이 이미 붙었으면 건드리지 않는다. */
    fun detach(owner: Any) {
        if (this.owner !== owner) return
        this.owner = null; sender = null; state = null; editSender = null; linkUp = false; focus = null
        onChange?.invoke()
    }

    fun received(owner: Any, s: State) {
        if (this.owner !== owner) return
        val changed = s != state
        state = s
        if (changed) AppLog.i("Ime", "state on=${s.on?.let { if (it) "on" else "off" } ?: "unknown"} want=${if (s.wantOn) "on" else "off"} by=${s.by} err=${s.err}")
        prefs?.edit()?.putBoolean(KEY_LAST, s.wantOn)?.apply()
        onChange?.invoke()
    }

    /** 바꿔 달라고 보낸다. 접속 전(상태를 받기 전)이면 false. 결과는 다음 IME_STATE 로 온다. */
    fun request(on: Boolean, from: String): Boolean {
        val send = sender
        if (send == null || state == null) {
            AppLog.i("Ime", "set_refused on=$on from=$from why=not_connected")
            return false
        }
        AppLog.i("Ime", "set_req on=$on from=$from")
        io.github.tunameatball.scrcpyrelay.log.Bg.thread("ime-set") { runCatching { send(on) }.onFailure { AppLog.w("Ime", "set_send_fail err=${it.javaClass.simpleName}") } }
        return true
    }
}
