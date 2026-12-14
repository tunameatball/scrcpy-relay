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
    }
}
