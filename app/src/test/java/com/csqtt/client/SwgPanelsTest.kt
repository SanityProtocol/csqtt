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

    /** The review's fix round (card p3-create-swg): what the cards and the runs say and keep, function by function. */
    @Test
    fun theFixRoundsWordsAndFlagsHold() {
        // «Повторить» of an install goes over what it left: the flag is kept with the run (EK3)
        val again = RunRecord(RunRequest(Work.SwgInstall, "swgPanel", swg = SwgSpec(node = SwgNodeAsk("p", "n", false, "e"), again = true)), "swgPanel", 5)
        assertEquals(true, RunRecord.decode(again.encode())!!.request.swg?.again)
        assertEquals(false, RunRecord.decode(RunRecord(RunRequest(Work.SwgInstall, "x", swg = SwgSpec()), "x", 5).encode())!!.request.swg?.again)
        // no «Отменить» once swgPanel's installer or uninstaller runs, nor for a server made through a panel (ES3, O10)
        val install = RunProgress(RunRequest(Work.SwgInstall, "x"), "x", 0)
        assertTrue(install.cancellable)
        assertFalse(install.copy(phase = "swg install").cancellable)
        assertFalse(install.copy(phase = "uninstall").cancellable)
        assertFalse(RunProgress(RunRequest(Work.SwgCreate, "x"), "x", 0).cancellable)
        // the app's own Russian cause shows as it is; a server made through a panel says what the panel holds (O7, O1)
        val failed = RunEnd(RunRequest(Work.SwgCreate, "x"), "x", "failed-not-rolled-back", cause = "Нода не запустила сервер: порт занят")
        assertEquals("Нода не запустила сервер: порт занят", RunTexts.shownCause(failed))
        assertTrue(RunTexts.left(failed)!!.startsWith("Сервер остался в панели"))
        assertTrue(RunTexts.left(failed.copy(kind = RunEnd.LOST))!!.startsWith("Сервер создаётся через панель"))
        // a panel before card 2 and card 2's own refusals in words (U11)
        assertEquals("Нужна swgPanel 1.8.13 или новее: обновите панель", SwgWords.refusal(SwgAnswer.Refused(404, "not_found", "no such route")))
        assertTrue(SwgWords.refusal(SwgAnswer.Refused(409, "not_reported", "the node has not reported it")).startsWith("Нода ещё не сообщила"))
        // installed-not-working's reasons, from swgPanel's result file, in words with what to do (O12)
        for (why in listOf("the panel is installed but did not start", "the local node did not sync with the panel within 40 s",
            "the panel runs but did not answer within the wait", "the node did not sync with its panel within 40 s",
            "the panel did not answer within the wait (it may still be issuing its certificate)")) {
            assertEquals(why, "Проверьте сервер через минуту", RunCauses.said(why)?.advice)
        }
        assertEquals("Нода не связалась с панелью за 40 с", RunCauses.said("the node did not sync with its panel within 40 s")?.fact)
    }
}
