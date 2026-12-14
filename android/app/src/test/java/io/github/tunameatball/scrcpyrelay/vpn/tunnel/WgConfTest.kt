package io.github.tunameatball.scrcpyrelay.vpn.tunnel

import io.github.tunameatball.scrcpyrelay.vpn.tunnel.WgConf.Error
import io.github.tunameatball.scrcpyrelay.vpn.tunnel.WgConf.Field
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WgConfTest {
    // 시험용 키(실제 피어 키 아님): 32바이트 base64
    private val priv = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it * 7 + 1).toByte() })
    private val pub = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it * 3 + 2).toByte() })
    private val psk = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it + 9).toByte() })

    private val text = """
        [Interface]
        PrivateKey = $priv
        Address = 10.0.0.7/32
        DNS = 10.0.0.1
        # 주석
        [Peer]
        PublicKey = $pub
        PresharedKey = $psk
        Endpoint = vpn.example.com:51820
        AllowedIPs = 10.0.0.0/24
        PersistentKeepalive = 25
    """.trimIndent()

    @Test fun parseAndRoundTrip() {
        val c = WgConf.parse(text)
        assertEquals(listOf("10.0.0.7/32"), c.addresses)
        assertEquals(listOf("10.0.0.1"), c.dns)
        assertEquals("vpn.example.com:51820", c.endpoint)
        assertEquals(25, c.keepalive)
        assertTrue(c.validate().isEmpty())
        // 원문 → 칸 → 원문 → 칸 이 같다(칸 편집과 원문 편집이 같은 결과)
        assertEquals(c, WgConf.parse(c.toWgQuick()))
    }

    @Test fun badInputsGiveFieldErrors() {
        val ok = WgConf.parse(text)
        assertEquals(Error.KEY_FORMAT, ok.copy(privateKey = "abc").validate()[Field.PRIVATE_KEY])
        assertEquals(Error.REQUIRED, ok.copy(peerPublicKey = "").validate()[Field.PEER_PUBLIC_KEY])
        assertEquals(Error.CIDR, ok.copy(addresses = listOf("10.0.0.7")).validate()[Field.ADDRESS])
        assertEquals(Error.CIDR, ok.copy(allowedIps = listOf("10.0.0.0/33")).validate()[Field.ALLOWED_IPS])
        assertEquals(Error.IP, ok.copy(dns = listOf("dns.example")).validate()[Field.DNS])
        // 경계값
        assertNull(ok.copy(mtu = 1280).validate()[Field.MTU]); assertNull(ok.copy(mtu = 1500).validate()[Field.MTU])
        assertEquals(Error.MTU_RANGE, ok.copy(mtu = 1279).validate()[Field.MTU]); assertEquals(Error.MTU_RANGE, ok.copy(mtu = 1501).validate()[Field.MTU])
        assertNull(ok.copy(keepalive = 0).validate()[Field.KEEPALIVE]); assertNull(ok.copy(keepalive = 65535).validate()[Field.KEEPALIVE])
        assertEquals(Error.KEEPALIVE_RANGE, ok.copy(keepalive = 65536).validate()[Field.KEEPALIVE])
        assertEquals(Error.ENDPOINT, ok.copy(endpoint = "host:0").validate()[Field.ENDPOINT])
        assertEquals(Error.ENDPOINT, ok.copy(endpoint = "host:65536").validate()[Field.ENDPOINT])
        assertNull(ok.copy(endpoint = "1.2.3.4:1").validate()[Field.ENDPOINT])
        assertNull(ok.copy(endpoint = "[2001:db8::1]:51820").validate()[Field.ENDPOINT])
        assertEquals(Error.ENDPOINT, ok.copy(endpoint = "no-port").validate()[Field.ENDPOINT])
        assertTrue(ok.copy(allowedIps = listOf("0.0.0.0/0")).routesEverything)
    }

    /** AllowedIPs 가 없으면 아무 대역도 채우지 않고 필수 칸 오류로 낸다(가져오기가 막힌다). */
    @Test fun missingAllowedIpsIsRequiredError() {
        val noAllowed = text.lines().filterNot { it.startsWith("AllowedIPs") }.joinToString("\n")
        val c = WgConf.parse(noAllowed)
        assertTrue(c.allowedIps.isEmpty())
        assertEquals(Error.REQUIRED, c.validate()[Field.ALLOWED_IPS])
        assertEquals(setOf(Field.ALLOWED_IPS), c.validate().keys)
        assertEquals(Error.REQUIRED, WgConf.parse(text.replace("AllowedIPs = 10.0.0.0/24", "AllowedIPs =")).validate()[Field.ALLOWED_IPS])
    }

    @Test fun badQrTextIsRejectedWithoutLeakingKeys() {
        for (bad in listOf("", "hello", "[Interface]\nPrivateKey = $priv", "[Peer]\nPublicKey = $pub", "PrivateKey = $priv\n[Interface]",
                "[Interface]\nnot a pair\n[Peer]", "[Interface]\nMTU = x\n[Peer]\nPublicKey = $pub", "$text\n[Peer]\nPublicKey = $pub")) {
            try {
                WgConf.parse(bad); fail("want ParseError for: ${bad.take(20)}")
            } catch (e: WgConf.Companion.ParseError) {
                assertFalse("키가 예외 메시지에", e.message!!.contains(priv) || e.message!!.contains(pub))
            }
        }
    }

    @Test fun keysNeverInLogs() {
        val c = WgConf.parse(text)
        assertFalse(c.toString().contains(priv)); assertFalse(c.toString().contains(psk))
        assertFalse(c.summary().contains(priv)); assertFalse(c.summary().contains(psk))
        val r = WgConf.redact(text)
        assertFalse(r.contains(priv)); assertFalse(r.contains(psk))
        assertTrue(r.contains("PrivateKey = (가림)"))
        assertTrue(r.contains("Endpoint = vpn.example.com:51820")) // 가리는 것은 키 줄만
    }

    @Test fun changedFieldsNamesOnly() {
        val a = WgConf.parse(text)
        val b = a.copy(endpoint = "x.example:51821", addresses = listOf("10.0.0.8/32"), privateKey = pub)
        assertEquals(listOf(Field.PRIVATE_KEY, Field.ADDRESS, Field.ENDPOINT), b.changedFields(a))
        assertEquals("private_key,address,endpoint", b.changedFields(a).joinToString(",") { it.key })
    }

    @Test fun routeDecision() {
        assertEquals(TunnelRoute.Route.EXTERNAL, TunnelRoute.decide(systemVpnUp = true, reachable = true))
        assertEquals(TunnelRoute.Route.ASK_SWITCH, TunnelRoute.decide(systemVpnUp = true, reachable = false))
        assertEquals(TunnelRoute.Route.EMBEDDED, TunnelRoute.decide(systemVpnUp = false, reachable = false))
        assertEquals(TunnelRoute.Route.DIRECT, TunnelRoute.decide(systemVpnUp = false, reachable = true))
    }

    @Test fun lifecycle() {
        fun on(e: TunnelLifecycle.Event, st: TunnelLifecycle.State) = TunnelLifecycle.on(e, st)
        var s = TunnelLifecycle.State()
        assertEquals(TunnelLifecycle.Action.Up, on(TunnelLifecycle.Event.NEEDED, s).first)
        assertEquals(TunnelLifecycle.Action.DownNow, on(TunnelLifecycle.Event.BACK_EXIT, s).first)
        assertEquals(TunnelLifecycle.Action.DownAfter(60_000), on(TunnelLifecycle.Event.BACKGROUND, s).first)
        assertEquals(TunnelLifecycle.Action.CancelPendingDown, on(TunnelLifecycle.Event.FOREGROUND, s).first)
        s = on(TunnelLifecycle.Event.VIEW_START, s).second
        assertEquals(TunnelLifecycle.Action.Keep, on(TunnelLifecycle.Event.BACKGROUND, s).first) // 보는 중에는 유지
        s = on(TunnelLifecycle.Event.VIEW_END, s).second
        assertEquals(TunnelLifecycle.Action.DownAfter(60_000), on(TunnelLifecycle.Event.BACKGROUND, s).first) // 보기가 끝나면 다시 60초 뒤
    }

    @Test fun backExitWhileTurningOnDownsAfterUp() {
        fun on(e: TunnelLifecycle.Event, st: TunnelLifecycle.State) = TunnelLifecycle.on(e, st)
        // 켜는 중(아직 안 켜짐) 뒤로 끝 → 켜기가 끝나면(UP_DONE) 바로 끈다
        val s = on(TunnelLifecycle.Event.BACK_EXIT, TunnelLifecycle.State()).second
        assertEquals(TunnelLifecycle.Action.DownNow, on(TunnelLifecycle.Event.UP_DONE, s).first)
        // 켜는 중 홈 → 켠 뒤 60초
        val h = on(TunnelLifecycle.Event.BACKGROUND, TunnelLifecycle.State()).second
        assertEquals(TunnelLifecycle.Action.DownAfter(60_000), on(TunnelLifecycle.Event.UP_DONE, h).first)
        // 다시 앞으로 오면 끄지 않는다
        val f = on(TunnelLifecycle.Event.FOREGROUND, s).second
        assertEquals(TunnelLifecycle.Action.Keep, on(TunnelLifecycle.Event.UP_DONE, f).first)
        // 보는 중이면 둔다
        val v = on(TunnelLifecycle.Event.VIEW_START, h).second
        assertEquals(TunnelLifecycle.Action.Keep, on(TunnelLifecycle.Event.UP_DONE, v).first)
    }
}

class WgFormTest {
    private val priv = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it * 7 + 1).toByte() })
    private val pub = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it * 3 + 2).toByte() })
    private val psk = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it + 9).toByte() })
    private val base = WgConf(privateKey = priv, addresses = listOf("10.0.0.7/32"), peerPublicKey = pub, presharedKey = psk,
        endpoint = "vpn.example.com:51820", allowedIps = listOf("10.0.0.0/24"), keepalive = 25)

    @Test fun fieldsAndTextGiveSameResult() {
        val (fromFields, e1) = WgForm.toConf(WgForm.fieldsOf(base).copy(endpoint = "h2.example:51821", mtu = "1420"), base)
        val text = WgForm.maskedText(base).replace("vpn.example.com:51820", "h2.example:51821").replace("[Peer]", "MTU = 1420\n[Peer]")
        val (fromText, e2) = WgForm.fromText(text, base)
        org.junit.Assert.assertTrue(e1.isEmpty()); org.junit.Assert.assertTrue(e2.isEmpty())
        org.junit.Assert.assertEquals(fromFields, fromText)
        org.junit.Assert.assertEquals(listOf(WgConf.Field.MTU, WgConf.Field.ENDPOINT), fromText.changedFields(base))
    }

    @Test fun maskedTextHidesKeysAndKeepsThemIfUntouched() {
        val t = WgForm.maskedText(base)
        org.junit.Assert.assertFalse(t.contains(priv)); org.junit.Assert.assertFalse(t.contains(psk))
        org.junit.Assert.assertEquals(base, WgForm.fromText(t, base).first)
        // 사용자가 키 줄을 바꾸면 그 값만 반영
        val newPriv = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 5 })
        val t2 = t.replaceFirst("PrivateKey = ${WgForm.MASK}", "PrivateKey = $newPriv")
        val c = WgForm.fromText(t2, base).first
        org.junit.Assert.assertEquals(newPriv, c.privateKey); org.junit.Assert.assertEquals(psk, c.presharedKey)
    }

    @Test fun fieldErrorsAtBoundaries() {
        val f = WgForm.fieldsOf(base)
        fun err(x: WgForm.Fields) = WgForm.toConf(x, base).second
        org.junit.Assert.assertEquals(WgConf.Error.MTU_RANGE, err(f.copy(mtu = "abc"))[WgConf.Field.MTU])
        org.junit.Assert.assertEquals(WgConf.Error.MTU_RANGE, err(f.copy(mtu = "1279"))[WgConf.Field.MTU])
        org.junit.Assert.assertNull(err(f.copy(mtu = ""))[WgConf.Field.MTU])
        org.junit.Assert.assertNull(err(f.copy(keepalive = "0"))[WgConf.Field.KEEPALIVE])
        org.junit.Assert.assertNull(WgForm.toConf(f.copy(keepalive = "0"), base).first.keepalive) // 0 = 끔
        org.junit.Assert.assertEquals(WgConf.Error.KEEPALIVE_RANGE, err(f.copy(keepalive = "65536"))[WgConf.Field.KEEPALIVE])
        org.junit.Assert.assertEquals(WgConf.Error.KEEPALIVE_RANGE, err(f.copy(keepalive = "-1"))[WgConf.Field.KEEPALIVE])
        org.junit.Assert.assertEquals(WgConf.Error.KEY_FORMAT, err(f.copy(presharedKey = "short"))[WgConf.Field.PRESHARED_KEY])
        org.junit.Assert.assertNull(err(f.copy(presharedKey = ""))[WgConf.Field.PRESHARED_KEY])
        org.junit.Assert.assertEquals(WgConf.Error.REQUIRED, err(f.copy(allowedIps = " , "))[WgConf.Field.ALLOWED_IPS])
    }

    @Test fun parseErrorFromTextHasNoKey() {
        try { WgForm.fromText("PrivateKey = $priv", base); org.junit.Assert.fail() }
        catch (e: WgConf.Companion.ParseError) { org.junit.Assert.assertFalse(e.message!!.contains(priv)) }
    }

    @Test fun parseErrorCarriesKindAndLineForScreenText() {
        fun kindOf(t: String) = try { WgConf.parse(t); null } catch (e: WgConf.Companion.ParseError) { e.kind to e.line }
        assertEquals(WgConf.Companion.Kind.NOT_PAIR to 2, kindOf("[Interface]\nnot a pair\n[Peer]"))
        assertEquals(WgConf.Companion.Kind.NO_PEER to 0, kindOf("[Interface]\nPrivateKey = $priv"))
        assertEquals(WgConf.Companion.Kind.UNKNOWN_SECTION to 1, kindOf("[Other]"))
        val num = try { WgConf.parse("[Interface]\nMTU = x\n[Peer]\nPublicKey = $pub"); null } catch (e: WgConf.Companion.ParseError) { e }
        assertEquals(WgConf.Companion.Kind.NOT_NUMBER, num?.kind); assertEquals("MTU", num?.name)
    }

    @Test fun localizedMaskIsAcceptedLikeDefault() {
        val t = WgForm.maskedText(base, "(hidden)")
        assertTrue(t.contains("PrivateKey = (hidden)"))
        assertEquals(base.privateKey, WgForm.fromText(t, base, "(hidden)").first.privateKey)
        // 편집 중 앱 언어가 바뀌어도 기본 표시를 알아본다.
        assertEquals(base.privateKey, WgForm.fromText(WgForm.maskedText(base), base, "(hidden)").first.privateKey)
    }
}
