package io.github.tunameatball.scrcpyrelay

import io.github.tunameatball.scrcpyrelay.OwnSettings.Vals
import io.github.tunameatball.scrcpyrelay.relay.RelayProtocol
import io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OwnSettingsTest {
    private fun vals(o: JSONObject) = Vals(o.getInt("fps"), o.getInt("kbps"), o.optInt("codec"))

    /** 웹 own.test.ts 와 같은 표. */
    @Test fun vectors() {
        val cases = JSONObject(File("../../protocol/own_vectors.json").readText()).getJSONArray("cases")
        assertTrue(cases.length() >= 10)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i); val ok = c.getJSONObject("ok"); val want = c.getJSONObject("want"); val name = c.getString("name")
            val applied = if (!ok.has("kbps")) null else RelayProtocol.Applied(ok.getInt("kbps"), ok.getBoolean("cap"), "", codecPref = ok.optInt("codec_pref"), pick = when (ok.getString("pick")) {
                "own" -> RelayProtocol.PICK_OWN; "apply" -> RelayProtocol.PICK_APPLY; "recent_change" -> RelayProtocol.PICK_RECENT_CHANGE; else -> RelayProtocol.PICK_FOLLOW })
            val mem = vals(c.getJSONObject("mem"))
            val s = OwnSettings.onOk(mem, vals(c.getJSONObject("sent")), ok.getInt("fps"), applied, if (ok.optBoolean("h265")) VideoCodec.H265 else VideoCodec.H264)
            assertEquals(name, vals(want.getJSONObject("send")), s.toSend(mem))
            assertEquals(name, vals(want.getJSONObject("shown")), s.shown(mem))
            assertEquals(name, want.getBoolean("follow"), s.follows(mem))
            assertEquals(name, if (applied == null) OwnSettings.Rate.OLD else if (applied.capSupported) OwnSettings.Rate.OK else OwnSettings.Rate.IGNORED, s.rate)
        }
    }

    /** 붙기 전에는 기억, 고르면 그 값만 바뀐다. 따르던 값을 내 것으로 기억하면 따르는 말이 사라진다. */
    @Test fun changeOneValue() {
        val mem = Vals(60, 4000)
        assertEquals(mem, OwnSettings.State().changed { it.copy(fps = 30) }.toSend(mem))
        val s = OwnSettings.onOk(mem, mem, 30, RelayProtocol.Applied(15000, true, "", pick = RelayProtocol.PICK_FOLLOW))
        assertEquals(Vals(60, 15000), s.changed { it.copy(fps = 60) }.toSend(mem))
        assertTrue(s.follows(mem)); assertTrue(s.follows(Vals(30, 4000))); assertEquals(false, s.follows(Vals(30, 15000)))
    }

    @Test fun codecState() {
        val mem = Vals(60, 0)
        fun st(avail: Int, why: Int) = OwnSettings.onOk(mem, mem, 60, RelayProtocol.Applied(8000, true, "", codecAvail = avail, codecWhy = why, pick = 0))
        assertEquals(listOf(false, true), listOf(1, 3).map { st(it, 0).avail })
        assertEquals(listOf(false, false, true), listOf(0, 1, 2).map { st(3, it).fell })
    }

    @Test fun rates() {
        assertTrue(OwnSettings.RATES.drop(1).all { it in 2000..25000 })
        assertEquals(listOf("8", "7.5", "25", "2.3"), listOf(8000, 7500, 25000, 2345).map(OwnSettings::mbps))
    }
}
