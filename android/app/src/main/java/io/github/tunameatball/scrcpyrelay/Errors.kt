package io.github.tunameatball.scrcpyrelay

import android.content.Context
import androidx.annotation.StringRes
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** 연결 실패를 사람 말로. 연결 화면과 영상 화면이 같이 쓴다. 두 문장은 줄을 나눠 어절 중간에서 끊기지 않게 한다. */
object Errors {
    fun describe(ctx: Context, e: Throwable): String = ctx.getString(describeRes(e))

    /** 화면 문구의 리소스 id(영어·한국어). 판정만 하므로 안드로이드 없이 시험할 수 있다. */
    @StringRes
    fun describeRes(e: Throwable): Int {
        val chain = generateSequence(e) { it.cause }.toList()
        val text = chain.joinToString(" ") { it.message.orEmpty() }
        return when {
            // 중계기에 닿지 않으면 다른 길이 없다. 보기 화면은 잠시 뒤 스스로 다시 붙는다.
            chain.any { it is io.github.tunameatball.scrcpyrelay.relay.RelayUnavailable && it.relayDown } -> R.string.err_relay_down
            chain.any { it is io.github.tunameatball.scrcpyrelay.relay.RelayUnavailable && it.starting } -> R.string.err_starting
            // 중계기의 ERR `shared_start: adb_unauthorized: …`: 기기에서 사람이 허용해야 한다
            "shared_start: adb_unauthorized" in text -> R.string.err_adb_auth
            // 중계기가 자기 키 파일을 읽지 못했다: 기기에서 할 일이 없다
            "shared_start: adb_key" in text -> R.string.err_adb_key
            chain.any { it is UnknownHostException } -> R.string.err_unknown_host
            chain.any { it is SocketTimeoutException || it is NoRouteToHostException } ||
                "EHOSTUNREACH" in text || "ENETUNREACH" in text || "ETIMEDOUT" in text ->
                R.string.err_unreachable
            "ECONNREFUSED" in text || chain.any { it is ConnectException } ->
                R.string.err_refused
            chain.any { it is IOException } -> R.string.err_disconnected
            else -> R.string.err_connect_failed
        }
    }
}
