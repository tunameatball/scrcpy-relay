package io.github.tunameatball.scrcpyrelay.ime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

/**
 * 중계기가 보내는 nonce([ImeAuth]). manifest 에서 INJECT_EVENTS 를 가진 쪽(shell·root)만 보낼 수 있게 막는다.
 * 값은 로그에 남기지 않는다(받았는지만).
 */
class NonceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        accept(intent.getStringExtra(EXTRA), SystemClock.elapsedRealtime())
    }

    companion object {
        const val EXTRA = "n"
        private const val TAG = "RV.Ime"

        fun accept(hex: String?, nowMs: Long) {
            Log.i(TAG, if (ImeAuth.put(hex, nowMs)) "nonce_set" else "nonce_bad")
        }
    }
}
