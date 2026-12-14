package io.github.tunameatball.scrcpyrelay.vpn.tunnel

import android.app.AlertDialog
import android.graphics.text.LineBreakConfig
import android.widget.TextView

/** 줄바꿈을 어절 단위로(한국어가 글자 중간에서 끊기지 않게). API 33 미만은 그대로 둔다(minSdk 30). */
fun TextView.phraseBreaks() {
    if (android.os.Build.VERSION.SDK_INT >= 33) lineBreakWordStyle = LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE
}

/** 확인창을 띄우고 본문 줄바꿈을 어절 단위로(0.3.0). */
fun AlertDialog.Builder.showPhrased(): AlertDialog = show().also {
    it.findViewById<TextView>(android.R.id.message)?.phraseBreaks()
}

/**
 * 키가 보이는 화면 가리기(FLAG_SECURE). 시험용: 디버그 빌드에서 debug_no_secure 파일이 있으면 가리지 않는다(화면 확인 스크린숏용).
 * 릴리스 빌드는 늘 가린다.
 */
object SecureScreen {
    fun set(a: android.app.Activity, on: Boolean) {
        val w = a.window
        if (on && !debugNoSecure(a)) w.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        else w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun apply(d: android.app.Dialog, a: android.app.Activity) {
        if (!debugNoSecure(a)) d.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    }

    /** 디버그 빌드이고 앱 전용 바깥 폴더(files/)에 debug_no_secure 파일이 있으면 true(adb shell touch 로 둔다). */
    private fun debugNoSecure(c: android.content.Context): Boolean =
        c.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
            java.io.File(c.getExternalFilesDir(null), "debug_no_secure").exists()
}
