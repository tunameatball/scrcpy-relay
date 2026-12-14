package io.github.tunameatball.scrcpyrelay.ime

/**
 * 입력기 사건 누계. 입력기 줄은 Redroid logcat 에만 남아 나중에 볼 수 없어서, 누계를 STATE 줄 끝 칸으로 중계기에 보낸다:
 * `edits_n= drop_no_ic_n= commit_fail_n= stale_n= bad_n= ver=`(+ why=connect 면 `create_at=`). 중계기 sanitizeState 를 지나도록
 * 소문자·숫자·`_`·`=` 만 쓴다(ver 는 versionCode, create_at 은 벽시계 ms). 글·힌트·글자 수는 없다.
 * 버림·실패가 생기면 `why=edit_drop` STATE 를 보내되 [DROP_STATE_MS] 에 한 번까지. 메인 스레드에서만 쓴다. 안드로이드 없이 시험한다.
 */
class ImeCounters(private val versionCode: Long, private val createdAtMs: Long) {
    /** 받은 편집 수(틀린 꼴 포함). */
    var edits = 0; private set
    /** 입력칸이 없어 버린 편집(키 말고 — 키는 키 이벤트로라도 보낸다). */
    var dropNoIc = 0; private set
    /** commitText 가 false(입력칸 연결이 이미 죽음). */
    var commitFail = 0; private set
    /** 낡은 sid 로 와서 버린 조합(③). */
    var stale = 0; private set
    /** 꼴이 틀린 편집. */
    var bad = 0; private set
    private var lastDropStateMs = Long.MIN_VALUE

    fun edit() { edits++ }
    fun bad() { bad++ }
    fun dropNoIc() { dropNoIc++ }
    fun commitFail() { commitFail++ }
    fun stale() { stale++ }

    /** STATE 줄 끝에 붙일 칸(앞 칸과 띄움 포함). why=connect 면 create_at 을 더한다. */
    fun stateFields(why: String): String =
        " edits_n=$edits drop_no_ic_n=$dropNoIc commit_fail_n=$commitFail stale_n=$stale bad_n=$bad ver=$versionCode" +
            if (why == WHY_CONNECT) " create_at=$createdAtMs" else ""

    /**
     * 버림·실패 뒤 `why=edit_drop` STATE 를 몇 ms 뒤 보낼지: 지난번 보낸 뒤 [DROP_STATE_MS] 가 지났으면 0, 아니면 남은 ms.
     * 부르는 쪽은 그때 한 번 보내고(기다리는 동안 생긴 버림도 그 줄의 누계에 든다) [dropStateSent] 를 부른다.
     */
    fun dropStateDelayMs(nowMs: Long): Long =
        if (lastDropStateMs == Long.MIN_VALUE) 0 else (lastDropStateMs + DROP_STATE_MS - nowMs).coerceAtLeast(0)

    fun dropStateSent(nowMs: Long) { lastDropStateMs = nowMs }

    companion object {
        const val DROP_STATE_MS = 5_000L
        const val WHY_CONNECT = "connect"
        const val WHY_EDIT_DROP = "edit_drop"
    }
}
