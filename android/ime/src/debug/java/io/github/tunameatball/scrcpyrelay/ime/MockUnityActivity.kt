package io.github.tunameatball.scrcpyrelay.ime

import android.app.Activity
import android.app.Dialog
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView

/**
 * 디버그 판만(원격 입력기 시험): Unity 2022.3 legacy 의 입력 다이얼로그 흉내. 실제 Unity 앱 logcat 에서 본 것과 같게:
 * 새 창(Dialog) + EditText(inputType 0x80001 TEXT|NO_SUGGESTIONS, imeOptions 0x2000006 DONE|NO_FULLSCREEN),
 * softInputMode STATE_ALWAYS_VISIBLE|ADJUST_PAN. **키보드가 보이지 않으면(1.6초 안에 ime 인셋이 안 서거나, 섰다가 내려가면) 닫는다**
 * — Unity 앱에서 본 "켜진 IME 가 없으면 1.6초 뒤 창이 닫힘" 을 흉내 낸다.
 * 로그(RV.MockUnity): shown, ime_visible, close why=…, text_len=N(글은 남기지 않는다 — 시험은 uiautomator 로 칸을 읽는다).
 * `am start -n io.github.tunameatball.scrcpyrelay.ime/.MockUnityActivity` 로 띄울 때마다 다이얼로그를 새로 연다.
 */
class MockUnityActivity : Activity() {
    private var dialog: Dialog? = null
    private var imeSeen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FrameLayout(this).apply {
            addView(TextView(this@MockUnityActivity).apply { text = "Mock Unity input (app screen)"; textSize = 20f; setPadding(40, 120, 40, 40) })
        })
    }

    override fun onResume() {
        super.onResume()
        if (dialog?.isShowing != true) openDialog()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent) // hide 같은 extras 를 새 것으로
        dialog?.dismiss()
        openDialog()
    }

    private fun openDialog() {
        imeSeen = false
        // `--ez hide true`: Unity hideInput 처럼 EditText 를 화면 밖으로 두고, Unity 가 그리듯 글을 따로(거울 칸) 보인다(③ 조합 겹침 시험).
        val hide = intent?.getBooleanExtra("hide", false) == true
        val mirror = TextView(this).apply { id = android.R.id.text1; textSize = 20f; setPadding(24, 24, 24, 24); text = "" }
        val edit = EditText(this).apply {
            inputType = 0x80001
            imeOptions = 0x2000006
            isSingleLine = true
            hint = "Chat"
            id = android.R.id.edit
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    Log.i(TAG, "text_len=${s?.length ?: 0}")
                    mirror.text = s?.toString().orEmpty() // 조합 중인 글도 함께(Unity 가 칸 글을 읽어 그리는 것처럼)
                }
            })
            setOnEditorActionListener { _, action, _ -> Log.i(TAG, "editor_action action=$action"); false }
        }
        val d = Dialog(this).apply {
            if (hide) {
                edit.translationX = -5000f
                setContentView(FrameLayout(this@MockUnityActivity).apply { addView(mirror); addView(edit) })
            } else setContentView(edit)
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
            // Unity 입력 다이얼로그처럼 화면 아래에 가로로 길게.
            window?.setGravity(android.view.Gravity.BOTTOM)
            window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setOnDismissListener { Log.i(TAG, "dismissed") }
        }
        dialog = d
        d.show()
        edit.requestFocus()
        Log.i(TAG, "shown hide=$hide")
        val decor = d.window!!.decorView
        decor.setOnApplyWindowInsetsListener { v, insets ->
            val vis = insets.isVisible(WindowInsets.Type.ime())
            val h = insets.getInsets(WindowInsets.Type.ime()).bottom
            if (vis && !imeSeen) { imeSeen = true; Log.i(TAG, "ime_visible h=$h") }
            // `--ez stay true`: 키보드가 내려가도 입력창을 두는 앱 흉내(입력칸을 다시 누르면 키보드가 다시 뜬다).
            if (!vis && imeSeen && d.isShowing && intent?.getBooleanExtra("stay", false) == true) Log.i(TAG, "ime_hidden_stay")
            else if (!vis && imeSeen && d.isShowing) {
                // 보이던 키보드가 내려갔다: Unity 처럼 닫는다(조금 기다려 잠깐 깜빡임은 넘긴다).
                v.postDelayed({ if (d.isShowing && decor.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false) close(d, "ime_hidden") }, 300)
            }
            v.onApplyWindowInsets(insets)
        }
        decor.postDelayed({ if (d.isShowing && !imeSeen) close(d, "no_ime_1600ms") }, 1600)
    }

    private fun close(d: Dialog, why: String) {
        Log.i(TAG, "close why=$why")
        d.dismiss()
    }

    companion object { private const val TAG = "RV.MockUnity" }
}
