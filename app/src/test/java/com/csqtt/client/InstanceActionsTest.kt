package com.csqtt.client

import com.csqtt.deploy.plan.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * «Сервер»'s cards (P3 B4a): for every kind of installation the engine tells apart, what its card says and which
 * actions it offers — the recommended one first, two in the row at most, removal behind ⋮ — and which profile of the
 * phone is on which server.
 */
class InstanceActionsTest {
    private val vps = 3
    private val host = "203.0.113.5"

    private fun views(report: String, profiles: List<ServerProfile> = emptyList()) =
        InstanceViews.of(Reports.box(report), vps, host, profiles)

    private fun InstanceView.row() = actions.map { it.text }
    private fun InstanceView.menu() = more.map { it.text }

    @Test
    fun `a running server of ours is connected to and restarted, and removed only from its menu`() {
        val view = views(Reports.report(more = Reports.ours("0a1b2c", 1))).single()
        assertEquals("CSQTT 2.6.0 · сборка SanityProtocol", view.title)
        assertEquals("systemd · работает · UDP 41111 · панель 41222", view.sub)
        assertEquals("sanity-csqtt-0a1b2c.service", view.name)
        assertEquals("работает" to Tone.Ok, view.state)
        assertTrue(view.live)
        assertNull(view.qualifier)
        assertEquals(listOf("Подключиться", "Перезапустить"), view.row())
        assertTrue("the recommended one is the primary button", view.actions[0].primary)
        assertFalse(view.actions[1].primary)
        assertEquals(listOf("Сертификат панели", "Удалить", "Удалить вместе с базой"), view.menu())
        assertFalse(view.more[0].danger)
        assertTrue(view.more.drop(1).all { it.danger } && view.more.none { it.primary })
        assertEquals("набранное подтверждение", view.more[2].sub)
        assertEquals("Профиля на телефоне нет: «Подключиться» создаст его и включит VPN", view.note)
    }

    @Test
    fun `an older server of ours offers the update first`() {
        val view = views(Reports.report(more = Reports.ours("0a1b2c", 1, version = "2.5.9"))).single()
        assertEquals(listOf("Обновить", "Подключиться"), view.row())
        assertEquals(Action.UPDATE, view.actions[0].action)
        assertTrue(view.actions[0].primary)
        assertTrue("Перезапустить" in view.menu())
    }

    @Test
    fun `a server of ours that keeps restarting is repaired, and says how often it restarted`() {
        val view = views(Reports.report(more = Reports.ours("0a1b2c", 1, state = "activating"))).single()
        assertEquals("перезапускается" to Tone.Danger, view.state)
        assertFalse(view.live)
        assertTrue(view.sub, view.sub.startsWith("systemd · 7 перезапусков"))
        assertEquals(listOf("Починить", "Журнал"), view.row())
        assertEquals("«Починить» ставит тот же выпуск заново, база клиентов остаётся", view.note)
        // ours on an older build: the repair puts on the build the app carries (Proposer's REPAIR of ours), and says what that
        // build turns on, as a stock server's move does (card p3-swg-connect; p3-prepublish's finding)
        val older = views(Reports.report(more = Reports.ours("0a1b2c", 1, state = "activating", version = "2.5.9"))).single()
        assertEquals(listOf("Починить", "Журнал"), older.row())
        assertEquals("«Починить» поставит сборку 2.6.0 вместо 2.5.9, база клиентов остаётся; старые приложения перестанут подключаться, " +
            "пока в панели сервера включена «Защита от сканеров»", older.note)
    }

    @Test
    fun `a server whose start just failed says it is restarting, with no count of 0`() {
        // systemd counts a restart only once its RestartSec is over (3 s in the app's units): until then it says 0, which is none
        // yet (card p3-server-envpass)
        val systemd = Reports.ours("0a1b2c", 1, state = "activating").map { it.replace("sub=dead", "sub=auto-restart").replace("restarts=7", "restarts=0") }
        val view = views(Reports.report(more = systemd)).single()
        assertEquals("перезапускается" to Tone.Danger, view.state)
        assertEquals("systemd · UDP 41111 · панель 41222", view.sub)
        // a count there is said as before
        val counted = views(Reports.report(more = systemd.map { it.replace("restarts=0", "restarts=1") })).single()
        assertTrue(counted.sub, counted.sub.startsWith("systemd · 1 перезапуск · "))
    }

    @Test
    fun `a 2_5_3 user's own server is found with «Обновить», and no warning about 2_1 clients`() {
        val view = views(Reports.fixture("v253main-systemd-noble")).single()
        assertEquals("CSQTT 2.5.3 · сборка SanityProtocol", view.title)
        assertEquals("csqtt.service", view.name)
        // no «Подключиться» on a stock server (card p3-engine-addresses: deferred): its profile comes with the move
        assertEquals(listOf("Обновить"), view.row())
        assertEquals(listOf("Удалить"), view.menu())
        assertNull(view.qualifier)
        assertEquals("Переедет на 2.6.0 с клиентами и паролями; старые приложения перестанут подключаться, пока в панели сервера " +
            "включена «Защита от сканеров»", view.note)
        assertTrue(view.sub, view.sub.contains("UDP 46000 · панель 46002"))
    }

    /**
     * Card p3-prepublish: «клиенты 2.5 подключатся как раньше» was false — the move turns on «Защита от сканеров» and «Только
     * DTLS» where the installed build did not keep them (its 2.5 store reads both as on), as the confirm says in orange. The
     * note says so for an update and a repair of someone else's install alike, and «как раньше» only where the build keeps both.
     */
    @Test
    fun `a stock server's move says the old apps stop connecting, unless its build keeps both protections`() {
        fun stock(base: String, exe: String = "") =
            views(Reports.report(base, edit = { if (it.startsWith("CSQTT_INV|exe|")) it + exe else it })).single()
        val cut = "старые приложения перестанут подключаться, пока в панели сервера включена «Защита от сканеров»"
        assertEquals("Переедет на 2.6.0 с клиентами и паролями; $cut", stock("v253main-systemd-noble").note)
        assertEquals("card 6's lock alone: «Только DTLS» still turns on", "Переедет на 2.6.0 с клиентами и паролями; $cut",
            stock("v253main-systemd-noble", "|lock=1|dtls=0").note)
        assertEquals("Переедет на 2.6.0 с клиентами и паролями; клиенты подключатся как раньше",
            stock("v253main-systemd-noble", "|lock=1|dtls=1").note)
        val broken = stock("v253main-systemd-noble+B2")
        assertEquals(listOf("Починить"), broken.row())
        assertEquals("«Починить» перенесёт сервер на 2.6.0 с клиентами и паролями; $cut", broken.note)
        // the words name no product (the operator, 2026-12-15)
        assertFalse(cut, listOf("iPhone", "csq-socks", "MRTT", "Rawline", "2.5").any { it in cut })
    }

    @Test
    fun `a 2_1 server is updated to this line, and its card says what that costs`() {
        val view = views(Reports.fixture("v219-systemd-noble")).single()
        assertEquals("2.1 — устарел" to Tone.Warn, view.qualifier)
        assertEquals(listOf("Обновить до 2.6"), view.row())
        assertEquals("После обновления клиенты 2.1 перестанут подключаться: им нужна новая ссылка", view.note)
    }

    @Test
    fun `another protocol's server is named and never acted on`() {
        val view = views(Reports.fixture("mrtt-systemd-noble")).first { it.title.startsWith("MRTT") }
        assertEquals("a build without a version read is named without one", "MRTT · ttrroyy", view.title)
        assertEquals("другой протокол" to Tone.Warn, view.qualifier)
        assertTrue(view.actions.isEmpty() && view.more.isEmpty())
        assertEquals("Другой протокол (MRTT)", view.note)
    }

    @Test
    fun `a profile is on the server whose port it dials, by the record it links or by the address it dials`() {
        val report = Reports.report(more = Reports.ours("0a1b2c", 1) + Reports.ours("0d4e5f", 2))
        val linked = ServerProfile(0, "Хельсинки", "vpn.example.net", 41111, vps)
        val byAddress = ServerProfile(1, "Запасной", "203.0.113.5", 42111, null)
        val elsewhere = ServerProfile(2, "Чужой", "198.51.100.9", 41111, null)
        val (first, second) = views(report, listOf(linked, byAddress, elsewhere))
        assertEquals(listOf(linked), first.profiles)
        // what the phone holds for it, never «подключён»: that word is the VPN's alone (§0 item 26, R1)
        assertEquals("Профиль на телефоне: «Хельсинки»", first.note)
        assertEquals(listOf(byAddress), second.profiles)
        assertNull(first.qualifier)
    }

    @Test
    fun `only a server of ours is promised back by «Восстановить»`() {
        val ours = views(Reports.report(more = Reports.ours("0a1b2c", 1))).single()
        assertEquals("база останется: «Восстановить» вернёт клиентов", ours.more.single { it.text == "Удалить" }.sub)
        // a stock install's leftovers are removed and no more: its removal leaves the base, and promises nothing of it
        val stock = views(Reports.fixture("v253main-systemd-noble")).single()
        assertEquals("база клиентов останется на сервере", stock.more.single { it.text == "Удалить" }.sub)
        // where no base was found, none is promised to stay
        assertNull(InstanceViews.shownAction(com.csqtt.deploy.plan.Offer(Action.REMOVE), Reports.CARRIED, ours = false, base = false).sub)
    }

    @Test
    fun `nothing is on leftovers, and a profile that dials nothing is on no server`() {
        // what is left of the user's 2.5.3 server still claims its port: the profile that dialled it is not «подключён»
        val left = views(Reports.fixture("v253main-systemd-noble+B13"), listOf(ServerProfile(0, "Мой", host, 46000, vps))).single()
        assertEquals("остатки" to Tone.Muted, left.state)
        assertTrue(left.profiles.isEmpty())
        assertEquals(listOf("Удалить остатки"), left.row())
        assertTrue("its own removal is its card's button, in the colour of what takes away", left.actions.single().danger)
        // a slot that only held the VPS record dials nothing: 46000 is the default of a profile that holds no port
        val slot = ServerProfile(3, "Дача", "", 46000, vps)
        val ours = views(Reports.report(more = Reports.ours("0a1b2c", 1)), listOf(slot)).single()
        assertNull("no proof: the slot dials nothing", ours.qualifier)
        assertTrue(ours.profiles.isEmpty())
        val stock = views(Reports.fixture("v253main-systemd-noble"), listOf(slot.copy(panelHost = host, webPort = 46002))).single()
        assertTrue(stock.profiles.isEmpty())
        // and still it holds its server's panel: «Подробнее» shows the sign-in from it (the panel's port is the server's)
        assertEquals(3, stock.panelHolder?.index)
        assertNull("no panel of a server that listens on another port", ours.panelHolder)
        assertNull(views(Reports.fixture("v253main-systemd-noble"), listOf(slot.copy(panelHost = host, webPort = 46102))).single().panelHolder)
        assertNull("a profile of another VPS", views(Reports.fixture("v253main-systemd-noble"), listOf(slot.copy(vps = null, panelHost = "198.51.100.9", webPort = 46002))).single().panelHolder)
        assertNull("nothing holds the panel of leftovers", views(Reports.fixture("v253main-systemd-noble+B13"), listOf(slot.copy(panelHost = host, webPort = 46002))).single().panelHolder)
        // a server that does not run: the same words, what the phone holds for it
        val stopped = views(Reports.report(more = Reports.ours("0a1b2c", 1, state = "inactive")), listOf(ServerProfile(0, "Хельсинки", host, 41111, vps))).single()
        assertEquals("остановлен" to Tone.Muted, stopped.state)
        // item 21 of 2.6.1: a server of ours gives its panel's sign-in over SSH, running or not; a stock one and leftovers do not
        assertEquals(listOf("0a1b2c", "0a1b2c", null, null), listOf(ours, stopped, stock, left).map { it.panelReadId })
        // its removal is the engine's second offer, and still not a button of the row: behind ⋮, with its question
        assertEquals(listOf("Запустить"), stopped.row())
        assertTrue("Удалить" in stopped.menu())
        assertEquals("Профиль на телефоне: «Хельсинки»", stopped.note)
    }

    @Test
    fun `a profile out of date is a proof, not a guess - one stale profile and one server without a profile`() {
        val one = Reports.report(more = Reports.ours("0a1b2c", 1))
        val stale = ServerProfile(0, "Хельсинки", host, 55645, vps)
        val view = views(one, listOf(stale)).single()
        assertEquals("профиль устарел" to Tone.Warn, view.qualifier)
        // one main button on a card (§0 item 26): «Обновить с сервера» in the place of «Подключиться», not beside it
        assertEquals(listOf("Обновить с сервера", "Перезапустить"), view.row())
        assertTrue(view.actions[0].primary)
        assertFalse(view.actions[1].primary)
        assertEquals("На сервере UDP 41111, в профиле «Хельсинки» — 55645. «Обновить с сервера» прочитает данные с сервера", view.note)

        // two servers without a profile: which of them the profile was for is not known, and nothing is claimed
        val two = Reports.report(more = Reports.ours("0a1b2c", 1) + Reports.ours("0d4e5f", 2))
        assertTrue(views(two, listOf(stale)).all { it.qualifier == null && it.row().first() == "Подключиться" })
        // a stock server without a profile beside ours: the profile may be the stock one's (the app reads no connection from
        // it, but a profile can be for it), so nothing is claimed of ours (card p3-engine-addresses, the review's F7)
        val beside = Reports.report(base = "v253main-systemd-noble", more = Reports.ours("0a1b2c", 1))
        assertEquals(2, views(beside, listOf(stale)).size)
        assertTrue(views(beside, listOf(stale)).all { it.qualifier == null && it.row().none { text -> text == "Обновить с сервера" } })
        // and a stock server alone is never called out of date: nothing would read its connection back
        assertTrue(views(Reports.fixture("v253main-systemd-noble"), listOf(stale)).single().let { it.qualifier == null && it.row() == listOf("Обновить") })
        // a profile that does not link this VPS is no proof of anything here
        assertNull(views(one, listOf(stale.copy(vps = null, host = "198.51.100.9"))).single().qualifier)
        // and a profile on the server's own port is in date
        assertNull(views(one, listOf(stale.copy(port = 41111))).single().qualifier)
    }

    /**
     * §0 item 26, change 1 (the operator, 2026-12-09: «If I am connected - why do I see "connect" buttons again?»): a
     * card's «Подключиться» by the phone's state for that server, one at most — none on the phone: the read-back and then
     * the VPN; its profile there: the pick and the start; the VPN on it: the green state; a profile proved out of date:
     * «Обновить с сервера», whatever the tunnel does; an update offered: «Обновить» first, then the slot.
     */
    @Test
    fun `a card's «Подключиться» follows the phone's state for its server`() {
        val one = Reports.report(more = Reports.ours("0a1b2c", 1))
        val mine = ServerProfile(6, "Хельсинки", host, 41111, vps)
        val other = ServerProfile(8, "Другой", "198.51.100.9", 41111, null)
        assertEquals(ConnectSlot.ReadAndConnect, views(one).single().connectSlot(runsOn = null))
        assertEquals("the tunnel on another server's profile", ConnectSlot.ReadAndConnect, views(one, listOf(other)).single().connectSlot(runsOn = 8))
        assertEquals(ConnectSlot.Connect, views(one, listOf(mine)).single().connectSlot(runsOn = null))
        assertEquals("the tunnel on another profile: the tap moves it", ConnectSlot.Connect, views(one, listOf(mine, other)).first().connectSlot(runsOn = 8))
        assertEquals(ConnectSlot.On, views(one, listOf(mine)).single().connectSlot(runsOn = 6))
        // two profiles on one server: the VPN on either is on this server
        assertEquals(ConnectSlot.On, views(one, listOf(mine, mine.copy(index = 9, name = "Второй"))).single().connectSlot(runsOn = 9))
        // out of date, by proof: «Обновить с сервера» outranks the rest, the tunnel on the stale profile or not
        val stale = mine.copy(port = 55645)
        assertEquals(ConnectSlot.Refresh, views(one, listOf(stale)).single().connectSlot(runsOn = 6))
        // an update offered: «Обновить» first, the slot second — the green state in its place while the VPN is on it
        val older = views(Reports.report(more = Reports.ours("0a1b2c", 1, version = "2.5.9")), listOf(mine)).single()
        assertEquals(listOf(Action.UPDATE, Action.CONNECT), older.actions.map { it.action })
        assertEquals(ConnectSlot.On, older.connectSlot(runsOn = 6))
        // a server that does not run offers no CONNECT: no slot
        assertNull(views(Reports.report(more = Reports.ours("0a1b2c", 1, state = "inactive")), listOf(mine)).single().connectSlot(runsOn = null))
    }

    /** §0 item 26, Q4 A: the green state says what «Главная» says of the tunnel, in a colour like Home's. */
    @Test
    fun `the green state is Home's word for the tunnel`() {
        assertEquals(TunnelLook("Подключено", Tone.Ok, busy = false, on = true), TunnelLook.of(ConnectionState.Connected(3)))
        assertEquals(TunnelLook("Подключение…", Tone.Accent, busy = true, on = true), TunnelLook.of(ConnectionState.Connecting))
        assertEquals(TunnelLook("Пауза", Tone.Warn, busy = false, on = true), TunnelLook.of(ConnectionState.PausedForWork))
        assertEquals("a stop under way is still on the card", true, TunnelLook.of(ConnectionState.Stopping).on)
        assertFalse(TunnelLook.of(ConnectionState.Idle).on)
        assertFalse(TunnelLook.of(ConnectionState.Failed("x")).on)
    }

    @Test
    fun `«Подробнее» lists what the inspection read, the client count of a server of ours with it`() {
        val box = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1, clients = 14)))
        val details = instanceDetails(box.entries.single().installation).toMap()
        assertEquals("sanity-csqtt-0a1b2c.service", details["Служба"])
        assertEquals("/opt/sanityprotocol/csqtt/0a1b2c/current/csqtt-server", details["Бинарник"])
        assertEquals("/var/lib/sanityprotocol/csqtt/0a1b2c", details["Каталог"])
        assertEquals("csqtt.db · 14 клиентов", details["База"])
        assertEquals("UDP 41111 · панель 41222", details["Порты"])
        assertTrue(details["Интерфейс"]!!.startsWith("sqc1"))
        // no process seen: no uptime to say
        assertNull(details["Запущен"])
        // a build whose version was not read has no row that starts with a dot
        assertTrue(instanceDetails(Reports.box(Reports.fixture("mrtt-systemd-noble")).entries.single().installation).none { it.second.isBlank() || it.second.startsWith(" ·") })
        val stock = Reports.box(Reports.fixture("v253main-systemd-noble")).entries.single().installation
        assertEquals("a stock server's clients are not counted", "csqtt.db", instanceDetails(stock).toMap()["База"])
    }
}
