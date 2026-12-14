package io.github.tunameatball.scrcpyrelay.input

import io.github.tunameatball.scrcpyrelay.scrcpy.Control
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 글자 종류별 시험 표(1.0.0, 특수문자도 놓치지 않게). 웹 web/test/keys.test.ts 와 같은 16줄. */
class KeyboardTextTest {

    private val table = listOf(
        Triple("영문", "Hello", "text"),
        Triple("숫자", "0123456789", "text"),
        Triple("ASCII 특수문자 전부", " !\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~", "text"),
        Triple("한글 완성형", "안녕하세요", "clipboard"),
        Triple("한글 자모", "ㅋㅋㅠㅠ", "clipboard"),
        Triple("한글+영문 섞임", "a한b", "clipboard"),
        Triple("일본어", "こんにちは", "clipboard"),
        Triple("중국어", "你好", "clipboard"),
        Triple("전각", "ＡＢＣ１２３！", "clipboard"),
        Triple("악센트 라틴", "café naïve", "clipboard"),
        Triple("통화·기호", "₩€£¥©®™★♥→", "clipboard"),
        Triple("이모지", "😀", "clipboard"),
        Triple("이모지 ZWJ·피부색", "👨‍👩‍👧‍👦👍🏽", "clipboard"),
        Triple("국기", "🇰🇷", "clipboard"),
        Triple("줄바꿈 섞인 붙여넣기", "a\nb", "clipboard"),
        Triple("탭 섞임", "a\tb", "clipboard"),
    )

    @Test
    fun everyKindHasItsPath() {
        for ((name, text, via) in table) {
            val p = TextPlan.plan(text)
            val got = when (p) { is TextPlan.Inject -> "text"; is TextPlan.Clipboard -> "clipboard"; null -> "none" }
            assertEquals(name, via, got)
            // 어느 길이든 보낸 글을 이으면 원래 글과 한 글자도 다르지 않다
            val sent = when (p) { is TextPlan.Inject -> p.parts.joinToString(""); is TextPlan.Clipboard -> p.text; null -> "" }
            assertEquals(name, text, sent)
        }
        // 키보드로 칠 수 있는 ASCII 인쇄 글자 95개 모두 INJECT_TEXT
        val all = (0x20..0x7e).map { it.toChar() }.joinToString("")
        assertTrue(TextPlan.plan(all) is TextPlan.Inject)
        assertNull(TextPlan.plan(""))
    }

    @Test
    fun longAsciiSplitsAt300AndNewlinesNormalize() {
        val p = TextPlan.plan("x".repeat(650)) as TextPlan.Inject
        assertEquals(listOf(300, 300, 50), p.parts.map { it.length })
        assertEquals(TextPlan.Clipboard("a\nb"), TextPlan.plan("a\r\nb"))
        assertEquals(TextPlan.Clipboard("a\nb"), TextPlan.plan("a\rb"))
    }

    private fun hex(b: okio.Buffer) = b.readByteArray().map { it.toInt() and 0xff }

    @Test
    fun messageBytesMatchWeb() {
        // web/test/keys.test.ts "text: 메시지 바이트" 와 같은 값
        assertEquals(listOf(1, 0, 0, 0, 2, 0x48, 0x69), hex(Control.text("Hi")))
        assertEquals(listOf(9, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 3, 0xed, 0x95, 0x9c), hex(Control.clipboard("한", true)))
        val e = hex(Control.clipboard("👍🏽", true))
        assertEquals(8, e[13]) // 길이(u32) 끝 바이트: UTF-8 8바이트
        assertEquals(14 + 8, e.size)
    }

    // ── 보내기 차례 ──

    private class FakeClock : SendQueue.Clock {
        var t = 0L
        private val timers = mutableListOf<Triple<Long, Int, () -> Unit>>()
        private var id = 0
        override fun now() = t
        override fun later(ms: Long, fn: () -> Unit): Any { id++; timers += Triple(t + ms, id, fn); return id }
        override fun cancel(handle: Any) { timers.removeAll { it.second == handle } }
        fun advance(ms: Long) {
            val end = t + ms
            while (true) {
                val n = timers.minByOrNull { it.first } ?: break
                if (n.first > end) break
                timers.remove(n); t = n.first; n.third()
            }
            t = end
        }
    }

    private fun label(o: SendQueue.Out) = when (o) {
        is SendQueue.Key -> "key${o.action}:${o.keycode}"
        is SendQueue.Text -> "text:${o.text}"
        is SendQueue.Paste -> "clip:${o.text}"
        is SendQueue.Commit -> "ime:${o.text}"
        is SendQueue.Compose -> "comp:${o.text}"
    }

    /** 원격 입력기가 붙어 있으면 글은 30ms 모아 COMMIT 하나로(클립보드·120ms 간격 없음), 키는 차례를 지킨다. */
    @Test
    fun remoteImeCommitsWithoutClipboardGap() {
        val c = FakeClock(); val sent = mutableListOf<String>()
        val q = SendQueue({ sent += label(it) }, c, remote = { true })
        q.text("안"); q.text("녕"); c.advance(31)
        q.text("하"); c.advance(31)
        q.text("ab\r\nc"); q.keyPress(66); c.advance(31)
        assertEquals(listOf("ime:안녕", "ime:하", "ime:ab\nc", "key0:66", "key1:66"), sent)
        assertEquals(3, q.commits); assertEquals(0, q.pastes)
    }

    @Test
    fun hangulSyllablesCommittedOneByOneBecomeOnePaste() {
        val c = FakeClock(); val sent = mutableListOf<String>()
        val q = SendQueue({ sent += label(it) }, c)
        q.text("안"); c.advance(10); q.text("녕"); c.advance(10); q.text("하세요")
        assertEquals(emptyList<String>(), sent)
        c.advance(SendQueue.TEXT_QUIET_MS)
        assertEquals(listOf("clip:안녕하세요"), sent)
    }

    @Test
    fun pasteGapAndKeysWaitBehindText() {
        val c = FakeClock(); val sent = mutableListOf<String>()
        val q = SendQueue({ sent += label(it) }, c)
        q.text("한"); c.advance(SendQueue.TEXT_QUIET_MS)
        q.text("글"); c.advance(SendQueue.TEXT_QUIET_MS)
        q.keyPress(66) // Enter 는 '글' 뒤로
        assertEquals(listOf("clip:한"), sent)
        c.advance(SendQueue.PASTE_GAP_MS)
        assertEquals(listOf("clip:한", "clip:글", "key0:66", "key1:66"), sent)
    }

    @Test
    fun keysGoNowAndAsciiIsInjectText() {
        val c = FakeClock(); val sent = mutableListOf<String>()
        val q = SendQueue({ sent += label(it) }, c)
        q.keyPress(67)
        q.text("!"); q.keyPress(66)
        assertEquals(listOf("key0:67", "key1:67"), sent)
        c.advance(SendQueue.TEXT_QUIET_MS)
        assertEquals(listOf("key0:67", "key1:67", "text:!", "key0:66", "key1:66"), sent)
        assertEquals(0, q.pending)
    }

    @Test
    fun flushSendsWaitingTextAtOnce() {
        val c = FakeClock(); val sent = mutableListOf<String>()
        val q = SendQueue({ sent += label(it) }, c)
        q.text("abc")
        q.flush()
        assertEquals(listOf("text:abc"), sent)
    }
}

/** ③ 조합 글(Compose)은 앞에 기다리는 확정 글 뒤에, 잇단 조합은 마지막 것만. */
class ComposeQueueTest {
    private class Clock : SendQueue.Clock {
        var t = 0L; val timers = mutableListOf<Pair<Long, () -> Unit>>()
        override fun now() = t
        override fun later(ms: Long, fn: () -> Unit): Any { val p = (t + ms) to fn; timers += p; return p }
        override fun cancel(handle: Any) { timers.remove(handle) }
        fun advance(ms: Long) { t += ms; timers.filter { it.first <= t }.forEach { timers.remove(it); it.second() } }
    }

    @org.junit.Test fun composeAfterPendingCommit() {
        val c = Clock(); val sent = mutableListOf<String>()
        val q = SendQueue({ sent += when (it) { is SendQueue.Commit -> "ime:${it.text}"; is SendQueue.Compose -> "comp:${it.text}"; else -> it.toString() } }, c, remote = { true })
        q.compose("ㅎ"); q.compose("하")            // 기다리는 것이 없으면 바로
        q.text("한"); q.compose("ㄱ"); q.compose("그") // 확정 글 뒤에, 잇단 조합은 마지막 것만
        c.advance(31)
        org.junit.Assert.assertEquals(listOf("comp:ㅎ", "comp:하", "ime:한", "comp:그"), sent)
    }
}

/** 1.0.7: 조합 보이기는 저장값이 없을 때만 켬, 사용자가 끈 값·켠 값은 그대로. */
class ComposePrefTest {
    @org.junit.Test fun defaultOnKeepsSaved() {
        val p = io.github.tunameatball.scrcpyrelay.connect.FakePrefs()
        org.junit.Assert.assertTrue(ComposePref.on(p))
        ComposePref.set(p, false)
        org.junit.Assert.assertFalse(ComposePref.on(p))
        ComposePref.set(p, true)
        org.junit.Assert.assertTrue(ComposePref.on(p))
    }
}
