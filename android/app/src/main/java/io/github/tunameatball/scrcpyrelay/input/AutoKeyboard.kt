package io.github.tunameatball.scrcpyrelay.input

/**
 * 원격 입력기 포커스 알림: Redroid 앱의 입력칸이 키보드를 원하면(IME_INFO focus=1 show=1) 앱 키보드 칸을 저절로 열고,
 * 입력칸이 떠나면(focus=0 또는 show=0) [CLOSE_DELAY_MS] 뒤 닫는다. 사용자가 [키보드] 로 직접 연 칸은 저절로 닫지 않는다.
 * 안드로이드와 떨어져 있어 단위 시험으로 본다(AutoKeyboardTest).
 */
class AutoKeyboard {
    /** IME_INFO 의 포커스 칸. */
    data class Focus(val focus: Boolean, val show: Boolean, val kind: String, val action: Int, val sid: Int,
                     /** 입력기 띠 윗변·화면 높이(Redroid px, 입력기 0.2.0~). 0 이면 모른다. */
                     val imeTop: Int = 0, val dispH: Int = 0,
                     /** 입력기가 조합(③ COMPOSE)을 받는가(입력기 0.3.0~, password 칸은 아님). */
                     val comp: Boolean = false) {
        val wantsKeyboard get() = focus && show
        /** 띠 윗변의 화면 비율(0~1). 모르면 null. */
        val imeTopRatio: Float? get() = if (imeTop in 1 until dispH) imeTop.toFloat() / dispH else null
    }

    enum class Act { OPEN, CLOSE_LATER, NONE }

    /** 지금 열린 칸을 이 규칙이 열었나(그래야 저절로 닫는다). */
    var autoOpened = false; private set
    private var lastWants = false
    private var lastSid = -1

    /** IME_INFO 가 올 때. [f] null = 입력기 길 down. [dockOpen] 은 지금 칸이 열려 있나. */
    fun onInfo(f: Focus?, dockOpen: Boolean): Act {
        val wants = f?.wantsKeyboard == true
        val rising = wants && (!lastWants || f!!.sid != lastSid)
        lastWants = wants
        if (f != null) lastSid = f.sid
        return when {
            rising && !dockOpen -> { autoOpened = true; Act.OPEN }
            // 입력기 길이 끊긴 것(f == null)은 닫지 않는다: 사용자는 예전 길로 계속 칠 수 있다.
            !wants && f != null && dockOpen && autoOpened -> Act.CLOSE_LATER
            else -> Act.NONE
        }
    }

    /** 늦춘 닫기 때가 됐다: 그 사이 다시 원하게 됐으면 닫지 않는다. */
    fun closeDue(dockOpen: Boolean): Boolean = !lastWants && dockOpen && autoOpened

    /** 사용자가 [키보드] 로 열었다(저절로 닫지 않는다). */
    fun userOpened() { autoOpened = false }

    /** 칸이 닫혔다(무슨 까닭이든). */
    fun closed() { autoOpened = false }

    companion object {
        /** 입력칸이 잠깐 바뀌는 사이(다이얼로그 다시 그림)에 닫혔다 열리지 않게. */
        const val CLOSE_DELAY_MS = 300L

        /** IME_INFO 한 줄 → 포커스. down 이거나 칸이 없으면 null. */
        fun parse(line: String): Focus? {
            val kv = line.trim().split(' ').mapNotNull { it.split('=', limit = 2).takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()
            if (kv["ime"] != "up" || kv["focus"] == null) return null
            return Focus(kv["focus"] == "1", kv["show"] == "1", kv["kind"] ?: "text", kv["action"]?.toIntOrNull() ?: 0, kv["sid"]?.toIntOrNull() ?: 0,
                kv["ime_top"]?.toIntOrNull() ?: 0, kv["disp_h"]?.toIntOrNull() ?: 0, kv["comp"] == "1")
        }

        /**
         * 가로에서 영상을 얼마나 밀어 올릴지(px). [videoTop]·[videoHeight] 는 화면의 영상 자리, [dockTop] 은 앱 칸 윗변.
         * 입력기 띠 윗변([ratio], 앱 입력창이 바로 위에 붙는 선)을 칸 바로 위([gap])에 둔다. 모르면 영상 아랫변을. 0 아래로는 밀지 않는다.
         */
        fun panPx(videoTop: Int, videoHeight: Int, dockTop: Int, gap: Int, ratio: Float?): Int {
            val anchor = videoTop + ((ratio ?: 1f) * videoHeight).toInt()
            return (anchor - (dockTop - gap)).coerceIn(0, videoHeight)
        }

        /** Redroid 앱 입력칸 종류 → 이 앱 칸의 inputType(폰 키보드 모양). 학습·제안은 늘 끈다. */
        fun inputType(kind: String): Int = when (kind) {
            "password" -> 0x00000001 or 0x00000080 // TEXT | VARIATION_PASSWORD
            "number" -> 0x00000002
            "decimal" -> 0x00000002 or 0x00002000
            "phone" -> 0x00000003
            "email" -> 0x00000001 or 0x00000020 or 0x00080000
            "uri" -> 0x00000001 or 0x00000010 or 0x00080000
            else -> 0x00000001 or 0x00080000 // TEXT | NO_SUGGESTIONS(지금과 같다)
        }
    }
}
