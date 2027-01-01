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
        // …until it has been silent for long (2.6.1 item 31); the note's words
        val silent = install.copy(phase = "swg install").beat("the swgPanel installer: quiet 11, stoppable")
        assertTrue(silent.cancellable && silent.waitingFor == null)
        assertFalse(install.copy(phase = "swg install").beat("the swgPanel installer: quiet 9").cancellable)
        assertNull(RunTexts.quiet("the swgPanel installer"))
        assertEquals(listOf("Установщик молчит 5 минут", "Установщик молчит 21 минуту", "Удаление молчит 12 минут"), listOf(
            RunTexts.quietNote(Work.SwgInstall, Quiet(5, false)).first, RunTexts.quietNote(Work.SwgInstall, Quiet(21, true)).first,
            RunTexts.quietNote(Work.SwgUninstall, Quiet(12, true)).first))
        assertFalse("остановить" in RunTexts.quietNote(Work.SwgInstall, Quiet(5, false)).second)
        assertTrue("остановить установку" in RunTexts.quietNote(Work.SwgInstall, Quiet(21, true)).second)
        assertFalse(RunProgress(RunRequest(Work.SwgCreate, "x"), "x", 0).cancellable)
        // card p3-swg-connect: a server's device asked of a panel is no run to stop either, and reads like a read-back
        assertFalse(RunProgress(RunRequest(Work.SwgConnect, "csqtt1"), "csqtt1", 0).cancellable)
        assertTrue(Work.SwgConnect.readsOnly)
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

    /**
     * Card p3-swg-connect (the operator, «A: like a standalone card»): a swgPanel server's row takes its profile, its slot and
     * its line by a standalone card's rules.
     */
    @Test
    fun aSwgServersRowConnectsAsAStandaloneCardDoes() {
        val p1 = ServerProfile(4, "Albania 2", "157.228.66.67", 56002, vps = 1)
        val p2 = ServerProfile(6, "Albania 3", "157.228.66.67", 56002, vps = 1)
        val other = ServerProfile(5, "Другой VPS", "198.51.100.1", 56002, vps = 2)
        val standalone = ServerProfile(2, "Albania", "157.228.66.67", 57605, vps = 1)
        val refs = mapOf(4 to SwgRef("vps:1", "n1", "csqtt1"), 6 to SwgRef("vps:1", "n1", "csqtt1"), 5 to SwgRef("vps:2", "n9", "csqtt1"))
        // its own: this VPS's, for this server; never another VPS's of the same name, never a standalone server's
        val mine = SwgRows.profiles(1, "csqtt1", listOf(p2, other, standalone, p1), refs)
        assertEquals(listOf(4, 6), mine.map { it.index })
        assertEquals(emptyList<ServerProfile>(), SwgRows.profiles(1, "csqtt2", listOf(p1, p2), refs))
        // the slot: none → read and connect; one, the VPN off → connect; on it → its word; the panel moved its port → refresh
        assertEquals(ConnectSlot.ReadAndConnect, SwgRows.slot(emptyList(), 56002, null))
        assertEquals(ConnectSlot.Connect, SwgRows.slot(mine, 56002, null))
        assertEquals(ConnectSlot.Connect, SwgRows.slot(mine, 56002, standalone.index))
        assertEquals(ConnectSlot.On, SwgRows.slot(mine, 56002, 6))
        assertEquals(ConnectSlot.Refresh, SwgRows.slot(mine, 56004, 4))
        // a port the box does not show (a stopped server) is never a moved one
        assertEquals(ConnectSlot.Connect, SwgRows.slot(mine, null, null))
        // the line: a standalone card's words
        assertEquals("Профиля на телефоне нет: «Подключиться» создаст его и включит VPN", SwgRows.note(emptyList(), 56002))
        assertEquals("Профиль на телефоне: «Albania 2»", SwgRows.note(listOf(p1), 56002))
        assertEquals("Профили на телефоне: «Albania 2», «Albania 3»", SwgRows.note(mine, 56002))
        assertEquals("На сервере UDP 56004, в профиле «Albania 2» — 56002. «Обновить с сервера» прочитает данные из панели", SwgRows.note(mine, 56004))
    }

    /** Card p3-swg-actions: what a row can do through its panel, and where «В панели» leads. */
    @Test
    fun aRowActsOnlyWhereThePanelSaysItCan() {
        val up = com.csqtt.deploy.inspect.SwgServer("csqtt1", 56002, true, 9)
        fun node(server: String, more: String = "") = SwgNodeView.of(JSONObject("""{"id":"n 1","name":"n"$more,"servers":[$server]}"""))
        val now = node("""{"iface":"csqtt1","port":56002,"state":"running","devices":0}""")
        assertEquals(0, now.servers.single().devices)
        assertEquals(SwgRows.Acts(restart = true, remove = true), SwgRows.acts(now, up))
        // no `devices`: a panel before 1.8.14 — nothing new, and nothing dead
        val older = node("""{"iface":"csqtt1","port":56002,"state":"running"}""")
        assertNull(older.servers.single().devices)
        assertEquals(SwgRows.Acts(), SwgRows.acts(older, up))
        assertEquals(SwgRows.Acts(), SwgRows.acts(null, up))
        // stopped, in the panel or on the box: only its delete; a failover node's: neither
        assertEquals(SwgRows.Acts(remove = true), SwgRows.acts(node("""{"iface":"csqtt1","state":"stopped","devices":2}"""), up))
        assertEquals(SwgRows.Acts(remove = true), SwgRows.acts(now, up.copy(running = false)))
        assertEquals(SwgRows.Acts(), SwgRows.acts(node("""{"iface":"csqtt1","state":"running","devices":2}""", ""","failover_of":"n0""""), up))
        assertEquals(SwgRows.Acts(leaving = true), SwgRows.acts(node(""), up))
        for (work in listOf(Work.SwgRestart, Work.SwgRemove)) assertFalse(RunProgress(RunRequest(work, "csqtt1"), "csqtt1", 0).cancellable)
    }

    @Test
    fun theDeletesQuestionSaysHowManyLoseItAndNeverWho() {
        val mine = listOf(ServerProfile(4, "Albania 2", "157.228.66.67", 56002, vps = 1))
        val three = Confirmations.swgRemove("csqtt1", 3, mine)
        assertEquals("Удалить csqtt1?", three.title)
        assertTrue(three.lead!!.startsWith("Этот сервер потеряют 3 устройства") && "нельзя" in three.lead)
        assertTrue(three.facts.any { "новая ссылка" in it.second } && three.danger && three.withBase == null && three.phrase == null)
        assertTrue(Confirmations.swgRemove("csqtt1", 1, mine).lead!!.startsWith("Этот сервер потеряет 1 устройство"))
        assertTrue(Confirmations.swgRemove("csqtt1", 0, mine).lead!!.startsWith("На сервере нет устройств"))
        assertEquals(listOf(4), three.request.tunnelProfiles)
        assertFalse(Confirmations.swgRestart("csqtt1", mine).danger)
    }
}
