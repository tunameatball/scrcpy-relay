package io.github.tunameatball.scrcpyrelay.vpn

import io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** VPN 자동 켜기(1.0.2) 판단. */
class VpnAutoTest {
    private fun d(on: Boolean = true, config: Boolean = true, ours: Boolean = false, turning: Boolean = false, other: Boolean = false, consent: Boolean = false) =
        VpnAuto.decide(on, config, ours, turning, other, consent)

    @Test fun onWithConfigTurnsOn() = assertEquals(Step.UP, d())

    @Test fun offNeverTurnsOn() {
        assertEquals(Step.OFF, d(on = false))
        // 꺼짐이 무엇보다 앞선다: 다른 VPN·허용 없음이어도 아무것도 하지 않는다.
        assertEquals(Step.OFF, d(on = false, other = true, consent = true))
    }

    @Test fun skipReasons() {
        assertEquals(Step.NO_CONFIG, d(config = false))
        assertEquals(Step.ALREADY_UP, d(ours = true))
        assertEquals(Step.TURNING_ON, d(turning = true))
        // 다른 VPN 이 켜져 있으면 바꾸지 않는다(연결 때 묻는다).
        assertEquals(Step.OTHER_VPN, d(other = true))
        // 허용 창은 앱을 열자마자 띄우지 않는다(연결 때 묻는다).
        assertEquals(Step.CONSENT_NEEDED, d(consent = true))
    }

    @Test fun firstRunDefaultIsOff() {
        // 새로 깔면 꺼짐(설정이 있어도). 사용자가 설정에서 켠다.
        assertEquals(false, VpnAuto.initial(stored = null))
        // 한 번 정했으면(사용자가 바꿨어도) 다시 정하지 않는다.
        assertNull(VpnAuto.initial(stored = false))
        assertNull(VpnAuto.initial(stored = true))
    }

    @Test fun effectiveNeedsConfig() {
        assertTrue(VpnAuto.effective(stored = true, hasConfig = true))
        assertFalse(VpnAuto.effective(stored = true, hasConfig = false))
        assertFalse(VpnAuto.effective(stored = false, hasConfig = true))
    }
}
