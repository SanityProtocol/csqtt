package com.csqtt.client

import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** swgPanel's app API as the phone reads it (card p3-create-swg; the panel's API.md «The CSQTT app's API»). */
class SwgPanelsTest {
    private fun code(u: String, k: String, t: String = "abc.def") =
        "swga1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(JSONObject().put("u", u).put("k", k).put("t", t).toString().toByteArray())

    @Test
    fun aPanelsCodeIsReadFromAScanOrAPaste() {
        val k = "AB".repeat(32)
        val read = SwgCode.read("Код: " + code("https://panel.example.net/", k) + " (15 минут)")!!
        assertEquals("https://panel.example.net", read.url)
        // the pin as its sha256 in lower case; a code printed on the panel's own box has neither address nor pin
        assertEquals(k.lowercase(), read.pin)
        assertEquals("" to "", SwgCode.read(code("", ""))!!.let { it.url to it.pin })
        // not a code: another QR, a code with no signed part, a pin that is no sha256
        assertNull(SwgCode.read("csqtt://connect?v=2&host=a&peer=1"))
        assertNull(SwgCode.read(code("https://p", "", t = "")))
        assertEquals("", SwgCode.read(code("https://p", "zz"))!!.pin)
    }

    @Test
    fun anAnswerIsItsDataARefusalByCodeOrAPanelTooOld() {
        val ok = SwgApi.read(200, """{"ok":true,"panel":{"version":"1.8.12","url":"https://p"},"data":{"token":"swgat_x"}}""")
        assertTrue(ok is SwgAnswer.Ok && ok.version == "1.8.12" && ok.data.optString("token") == "swgat_x")
        val refused = SwgApi.read(409, """{"ok":false,"panel":{"version":"1.8.12"},"code":"node_offline","synced":true,"error":"x"}""")
        assertEquals(SwgAnswer.Refused(409, "node_offline", "x", "", "", true), refused)
        assertEquals("Нода не на связи с панелью", SwgWords.refusal(refused as SwgAnswer.Refused))
        // a panel before 1.8.12 answers with no `panel` in it
        assertEquals(SwgAnswer.TooOld, SwgApi.read(404, "Not Found"))
        assertEquals(SwgAnswer.TooOld, SwgApi.read(401, """{"error":"login"}"""))
        // a body over 16 KiB: the panel's general answer, its own code kept
        assertEquals("too_large", (SwgApi.read(413, """{"ok":false,"code":"too_large"}""") as SwgAnswer.Refused).code)
    }

    @Test
    fun aDeviceBecomesTheLinkTheImporterReads() {
        val dev = SwgDevice.of(JSONObject("""{"host":"203.0.113.77","port":56002,"password":"Pw-1_xy9","hashes":["abcdefghijklmnop0123"],
            "teams":["https://teams.vk.com/call/join/AbCd"],"dion":["https://dion.vc/event/kqz-mtr-wpa"],"calls":"server","prov":"dion"}"""))
        val link = parseCsqttLink(dev.link("Тестовый"))!!
        assertEquals("203.0.113.77" to 56002, link.host to link.port)
        assertEquals("Pw-1_xy9", link.password)
        assertEquals(listOf("abcdefghijklmnop0123"), link.hashes)
        assertEquals("server" to "dion", link.calls to link.prov)
        assertEquals(listOf("https://dion.vc/event/kqz-mtr-wpa"), link.dion)
        assertEquals("Тестовый", link.name)
        // a panel before 1.8.13 sends none of card 2's keys: the link carries none
        val old = parseCsqttLink(SwgDevice.of(JSONObject("""{"host":"h.example","port":1,"password":"p","hashes":[]}""")).link(""))!!
        assertTrue(old.hashes.isEmpty() && old.teams.isEmpty() && old.calls == null && old.prov == null && old.name == null)
    }

    @Test
    fun thePanelsAreKeptAsAListAndTheInstallIdIsTheDeviceKeysOwn() {
        val list = listOf(SwgPanel.onVps(2, "swgat_a", "http://127.0.0.1:8088/"), SwgPanel.remote("https://p.example/", "", "swgat_b"))
        assertEquals(list, SwgPanels.decode(SwgPanels.encode(list)))
        assertEquals("vps:2" to "https://p.example", list[0].id to list[1].id)
        assertEquals(emptyList<SwgPanel>(), SwgPanels.decode("not json"))
        val id = SwgPanels.installId("0123456789abcdef0123456789abcdef")
        assertTrue(Regex("[0-9a-f]{32}").matches(id))
        assertFalse(id.contains("0123456789abcdef0123"))
        assertEquals("Google Pixel 8", SwgPanels.label("Google", "Pixel 8"))
        assertEquals("OnePlus CPH2747", SwgPanels.label("OnePlus", "CPH2747"))
        assertEquals("samsung SM-S918B", SwgPanels.label("samsung", "SM-S918B"))
        assertEquals(SwgRef("vps:2", "n1", "csqtt0"), SwgRef.parse(SwgRef("vps:2", "n1", "csqtt0").encode()))
        assertNull(SwgRef.parse("vps:2||csqtt0"))
    }

    @Test
    fun aCheckFindsThePortsOfServersTheNodeNoLongerHas() {
        val report = listOf(
            "CSQTT_PRE|swg|panel=bare|panel_state=active|node=bare|node_state=active|version=1.8.12|domain=|port=|base=|panel_url=|node_key=|recovery=0",
            "CSQTT_INV|unit|id=swg-csqtt-csqtt0.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=9|" +
                "file_state=enabled|fragment=x|exec=x|exec_ok=1|flags=--listen 0.0.0.0:56002|pre=|pre_status=|env=",
            "CSQTT_INV|swgport|iface=csqtt0|port=56002|fw=ufw",
            "CSQTT_INV|swgport|iface=csqtt2|port=56004|fw=ufw",
        ).let { it.joinToString("\n", postfix = "\nCSQTT_END|${it.size}\n") }
        assertEquals(listOf("csqtt2"), SwgPorts.stale(report))
        assertEquals(emptyList<String>(), SwgPorts.stale("CSQTT_END|0\n"))
    }
}
