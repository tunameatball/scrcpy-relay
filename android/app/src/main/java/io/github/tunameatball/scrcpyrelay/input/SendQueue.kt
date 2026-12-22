package io.github.tunameatball.scrcpyrelay.input

/**
 * 키보드 보내기 차례. 웹(web/src/input/queue.ts)과 같은 규칙:
 * 기기 클립보드는 하나라서 붙여넣기를 잇달아 보내면 뒤 것이 앞 것을 덮을 수 있다(한글 키보드는 음절마다 확정한다). 그래서
 * - 글은 [TEXT_QUIET_MS] 동안 더 오는 것을 이어 붙인 뒤 한 덩어리로 보낸다(INJECT_TEXT 또는 붙여넣기 하나).
 * - 붙여넣기 사이는 [PASTE_GAP_MS] 를 둔다. 기기 답(ACK)은 공유 서버가 버려 쓸 수 없다.
 * - 키(Enter·지우기·방향키)는 앞에 기다리는 글이 있으면 그 뒤에 보낸다(차례를 지킨다).
 * 한 스레드(화면 스레드)에서만 부른다. 시계는 주입한다(시험).
 */
class SendQueue(
    private val out: (Out) -> Unit,
    private val clock: Clock,
    private val onText: (via: String, chars: Int) -> Unit = { _, _ -> },
    /** 원격 입력기가 붙어 있나. 붙어 있으면 글은 [Commit] 하나로(클립보드·간격 없음), 키는 그대로 차례를 지킨다. */
    private val remote: () -> Boolean = { false },
) {
    sealed interface Out
    data class Key(val action: Int, val keycode: Int, val meta: Int) : Out
    data class Text(val text: String) : Out
    data class Paste(val text: String) : Out
    /** 원격 입력기로 넣을 글: 기기 클립보드를 거치지 않는다. */
    data class Commit(val text: String) : Out
    /** ③ 조합 중 글을 앱 입력칸에 보이기(빈 글 = 조합 지우기). 앞에 기다리는 글 뒤에 간다. */
    data class Compose(val text: String) : Out

    interface Clock {
        fun now(): Long
        fun later(ms: Long, fn: () -> Unit): Any
        fun cancel(handle: Any)
    }

    private sealed interface Item
    private class Msg(val out: Out) : Item
    private class Pending(var text: String, var at: Long) : Item

    private val q = ArrayDeque<Item>()
    private var timer: Any? = null
    private var lastPaste = Long.MIN_VALUE / 2
    var pastes = 0; private set
    var injects = 0; private set
    var commits = 0; private set
    val pending get() = q.size

    /** 키 메시지. 앞에 기다리는 것이 없으면 바로. */
    fun key(k: Key) {
        if (q.isEmpty()) out(k) else q.addLast(Msg(k))
    }

    /** ③ 조합 글. 앞에 기다리는 것이 없으면 바로, 있으면 그 뒤에(바로 앞도 조합이면 바꿔 끼운다). */
    fun compose(text: String) {
        val last = q.lastOrNull()
        when {
            q.isEmpty() -> out(Compose(text))
            last is Msg && last.out is Compose -> { q.removeLast(); q.addLast(Msg(Compose(text))) }
            else -> q.addLast(Msg(Compose(text)))
        }
    }

    /** 키 누름·뗌 한 쌍. */
    fun keyPress(keycode: Int, meta: Int = 0) {
        key(Key(0, keycode, meta)); key(Key(1, keycode, meta))
    }

    /** 글 조각. 바로 앞이 글이면 이어 붙인다. */
    fun text(t: String) {
        if (t.isEmpty()) return
        val now = clock.now()
        val last = q.lastOrNull()
        if (last is Pending) { last.text += t; last.at = now } else q.addLast(Pending(t, now))
        arm(TEXT_QUIET_MS)
    }

    private fun arm(ms: Long) {
        timer?.let { clock.cancel(it) }
        timer = clock.later(ms) { timer = null; pump() }
    }

    /** 줄 앞에서부터 보낼 수 있는 만큼 보낸다. */
    fun pump() {
        val now = clock.now()
        while (q.isNotEmpty()) {
            val it = q.first()
            if (it is Msg) { q.removeFirst(); out(it.out); continue }
            it as Pending
            val quiet = now - it.at
            if (quiet < TEXT_QUIET_MS && q.size == 1) { arm(TEXT_QUIET_MS - quiet); return }
            if (remote()) {
                q.removeFirst()
                out(Commit(it.text.replace("\r\n", "\n").replace('\r', '\n')))
                commits++
                onText("ime", it.text.codePointCount(0, it.text.length))
                continue
            }
            when (val p = TextPlan.plan(it.text)) {
                null -> q.removeFirst()
                is TextPlan.Clipboard -> {
                    val wait = lastPaste + PASTE_GAP_MS - now
                    if (wait > 0) { arm(wait); return }
                    q.removeFirst()
                    out(Paste(p.text))
                    lastPaste = now
                    pastes++
                    onText("clipboard", p.text.codePointCount(0, p.text.length))
                }
                is TextPlan.Inject -> {
                    q.removeFirst()
                    p.parts.forEach { part -> out(Text(part)) }
                    injects++
                    onText("text", it.text.length)
                }
            }
        }
    }

    /** 닫을 때: 기다리던 글·키를 지금 다 보낸다(붙여넣기 간격은 지킨다 — 남으면 타이머가 마저 보낸다). */
    fun flush() {
        q.forEach { if (it is Pending) it.at = Long.MIN_VALUE / 2 }
        pump()
    }

    companion object {
        const val TEXT_QUIET_MS = 30L
        /** 붙여넣기 사이 최소 간격. 앞 붙여넣기가 클립보드를 읽기 전에 다음 글로 덮이지 않게. */
        const val PASTE_GAP_MS = 120L
    }
}
