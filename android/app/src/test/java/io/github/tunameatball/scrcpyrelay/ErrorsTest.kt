package io.github.tunameatball.scrcpyrelay

import org.junit.Assert.assertEquals
import org.junit.Test

class ErrorsTest {
    @Test fun failuresMapToScreenTextResources() {
        assertEquals(R.string.err_unknown_host, Errors.describeRes(java.net.UnknownHostException("x")))
        assertEquals(R.string.err_unreachable, Errors.describeRes(java.io.IOException("w", java.net.SocketTimeoutException())))
        assertEquals(R.string.err_refused, Errors.describeRes(java.io.IOException("connect failed: ECONNREFUSED")))
        assertEquals(R.string.err_disconnected, Errors.describeRes(java.io.EOFException()))
        assertEquals(R.string.err_connect_failed, Errors.describeRes(IllegalStateException()))
        assertEquals(R.string.err_relay_down,
            Errors.describeRes(io.github.tunameatball.scrcpyrelay.relay.RelayUnavailable("refused", relayDown = true)))
        // 기기가 중계기를 허용하지 않은 것과 답하지 않는 것은 다른 글(중계기 ERR 의 까닭)
        fun refused(why: String) = Errors.describeRes(io.github.tunameatball.scrcpyrelay.relay.RelayUnavailable("refused:shared_start: $why"))
        assertEquals(R.string.err_adb_auth, refused("adb_unauthorized: adb: device has not allowed this relay"))
        assertEquals(R.string.err_adb_key, refused("adb_key: adb: the relay can't read its adb key (see the relay log)"))
        assertEquals(R.string.err_disconnected, refused("adb_unreachable: dial tcp: i/o timeout"))
    }
}
