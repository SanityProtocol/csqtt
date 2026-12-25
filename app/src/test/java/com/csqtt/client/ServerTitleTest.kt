package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import com.csqtt.deploy.plan.Action
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.Credentials
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A server's own name on the phone (card p3-server-title): its card, its questions, its profiles; none, and all is as it was. */
class ServerTitleTest {
    private val host = "203.0.113.5"
    private val odd = "\"Дом\" $(id) 'a"
    private val unit = "sanity-csqtt-0a1b2c.service"

    private fun view(title: String): Pair<ServerBox, InstanceView> {
        val box = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1, title = title)))
        return box to InstanceViews.of(box, 3, host, emptyList()).single { it.key == unit }
    }

    @Test
    fun `a named server's card is called by its name and its service is in the questions`() {
        val (plainBox, plain) = view("")
        assertEquals("CSQTT 2.6.0 · сборка SanityProtocol", plain.title)
        assertTrue(plain.sub, plain.sub.startsWith("systemd · работает") && plain.sub.endsWith("UDP 41111 · панель 41222"))
        val (box, named) = view(odd)
        assertEquals(odd, named.title)
        assertEquals("CSQTT 2.6.0 · " + plain.sub, named.sub)
        assertEquals(plain.key to plain.name, named.key to named.name)
        assertTrue(plain.renames && named.renames)

        fun ask(on: ServerBox, view: InstanceView, action: Action) = Confirmations.of(on, view, action, 0, host)!!.let { it.title to it.subtitle }
        assertEquals("Удалить $unit?" to null, ask(plainBox, plain, Action.REMOVE))
        assertEquals("Удалить «$odd»?" to unit, ask(box, named, Action.REMOVE))
        assertEquals("Перезапустить $unit" to null, ask(plainBox, plain, Action.RESTART))
        assertEquals("Перезапустить «$odd»" to unit, ask(box, named, Action.RESTART))
        val restart = Confirmations.of(box, named, Action.RESTART, 0, host)!!
        assertEquals("«$odd» будет перезапущен: клиенты переподключатся", restart.will.first())
        // what the run is asked for stays the installation, never its name: two servers may be called the same
        assertEquals(unit, restart.request.target)
        assertEquals("«$odd»", DeployPlans.of(restart.request, box, host, { Core(ByteArray(1), "2.6.0") }).name)
    }

    @Test
    fun `a create's name goes to its plan, its run's lines and its kept form`() {
        val box = Reports.box(Reports.report())
        val spec = CreateSpec.of(box.draft!!).copy(title = odd)
        val planned = DeployPlans.of(RunRequest(Work.Create, create = spec), box, host, { Core(ByteArray(1), "2.6.0") }, credentials = { Credentials.generate() })
        assertEquals("«$odd»", planned.name)
        assertEquals(odd, com.csqtt.deploy.inspect.ServerTitle.decode(planned.plan!!.values["title"].orEmpty()))
        val record = RunRecord(RunRequest(Work.Create, create = spec), planned.name, 5, runId = "r1")
        assertEquals(record, RunRecord.decode(record.encode()))
        val swg = RunRecord(RunRequest(Work.SwgCreate, swg = SwgSpec(server = SwgServerAsk("vps:3", "n1", "csqtt0", host, 46000, "10.78.0.0/24", odd))), "x", 5)
        assertEquals(swg, RunRecord.decode(swg.encode()))
        assertTrue(CreateSummary.will(spec, "0a1b2c", host, host, odd).startsWith("Новый сервер «$odd»: "))
        assertTrue(CreateSummary.will(spec.copy(title = ""), "0a1b2c", host, host, "x").startsWith("Новый сервер sqc-0a1b2c: "))
    }

    private fun key(name: String, index: Int) = stringPreferencesKey(SettingsStore.slotKeyName(name, index))

    /** VPS 4 «Хельсинки», and a connection of the user's own called «Дом». */
    private fun phone(): MutablePreferences = load(
        """{"strings": {"deploy_ip_4": "$host", "deploy_server_name_4": "Хельсинки"}, "ints": {"active_profile": 0, "connection_profile": 0}, "booleans": {}}""",
    ).also { it[key("peer", 0)] = "198.51.100.9"; it[key("profile_name", 0)] = "Дом" }

    private fun write(prefs: MutablePreferences, port: Int, title: String, made: Boolean = false) = SettingsStore.recordFromReadBack(
        prefs, 4, null, ServerRecord(host, port, port + 1, host, "MainPass16chars00", "admin", "w", "p", null, title = title, takesWay = made), true, { it }, { it }, 1_700_000_000_000)!!

    @Test
    fun `a server made again on the same port names the profile it had, unless the user did`() {
        val prefs = phone()
        val (a, b) = listOf(41111, 42111).map { write(prefs, it, "").profile }
        SettingsStore.renameProfileKeys(prefs, b, "Моё")
        // read back alone, it changes no name
        assertEquals("Хельсинки", write(prefs, 41111, "Дача").name)
        assertEquals(a to "Дача", write(prefs, 41111, "Дача", made = true).let { it.profile to it.name })
        assertEquals(b to "Моё", write(prefs, 42111, "Гараж", made = true).let { it.profile to it.name })
        // the same end written twice, and a server made with no name
        assertEquals("Дача", write(prefs, 41111, "Дача", made = true).name)
        assertEquals("Дача", write(prefs, 41111, "", made = true).name)
    }

    @Test
    fun `a new profile is called by the server, a second of the same name gets a number`() {
        val prefs = phone()
        assertEquals("Дом 2", write(prefs, 41111, "Дом").name)
        assertEquals("Дача", write(prefs, 42111, "Дача").name)
        assertEquals("Хельсинки", write(prefs, 43111, "").name)
    }

    @Test
    fun `a rename takes the profiles the app named, and never one the user did`() {
        val prefs = phone()
        val (a, b, c) = listOf(41111, 42111, 43111).map { write(prefs, it, "").profile }
        assertEquals("Хельсинки 2", SettingsStore.profileDisplayName(prefs, b))
        SettingsStore.renameProfileKeys(prefs, c, "Моё")
        assertEquals(listOf(b), SettingsStore.titleFollowers(prefs, 4, listOf(b, c), ""))
        SettingsStore.followTitleKeys(prefs, 4, listOf(b, c), "", "Дача")
        assertEquals(listOf("Хельсинки", "Дача", "Моё"), listOf(a, b, c).map { SettingsStore.profileDisplayName(prefs, it) })
        // renamed again, to a name another profile has; then to none: the VPS's again, made free
        SettingsStore.followTitleKeys(prefs, 4, listOf(b, c), "Дача", "Дом")
        assertEquals("Дом 2", SettingsStore.profileDisplayName(prefs, b))
        SettingsStore.followTitleKeys(prefs, 4, listOf(b, c), "Дом", "")
        assertEquals("Хельсинки 2", SettingsStore.profileDisplayName(prefs, b))
        // a panel's profile, whose link has just brought the name as it was typed: made free among the others, and left so
        prefs[key("profile_name", b)] = "Дом"
        repeat(2) {
            SettingsStore.followTitleKeys(prefs, 4, listOf(b), "Дом", "Дом")
            assertEquals("Дом 2", SettingsStore.profileDisplayName(prefs, b))
        }
        // a name that only begins the same way is not the app's
        prefs[key("profile_name", b)] = "Хельсинки 1-й"
        assertTrue(SettingsStore.titleFollowers(prefs, 4, listOf(b), "").isEmpty())
        // a participant's link has its own title
        prefs[key("profile_name", b)] = "Хельсинки"
        prefs[key("csqtt_link", b)] = Store253Snapshots.participantLink
        prefs[booleanPreferencesKey(SettingsStore.slotKeyName("csqtt_link_mode", b))] = true
        assertTrue(SettingsStore.titleFollowers(prefs, 4, listOf(b), "").isEmpty())
    }

    @Test
    fun `a panel that keeps names has the key, and only there a server is renamed`() {
        fun node(server: String) = SwgNodeView.of(JSONObject("""{"id":"n1","servers":[$server]}"""))
        val older = node("""{"iface":"csqtt0","state":"running","devices":1}""")
        val none = node("""{"iface":"csqtt0","state":"running","devices":1,"title":""}""")
        val named = node("""{"iface":"csqtt0","state":"running","devices":1,"title":"Дом "}""")
        assertEquals(listOf(null, "", "Дом"), listOf(older, none, named).map { it.servers.single().title })
        assertEquals(listOf("", "", "Дом"), listOf(older, none, named).map { SwgRows.title(it, "csqtt0") })
        assertEquals("", SwgRows.title(null, "csqtt0"))
        val mine = emptyList<ServerProfile>()
        assertEquals("Перезапустить csqtt0" to null, Confirmations.swgRestart("csqtt0", mine).let { it.title to it.subtitle })
        assertEquals("Удалить «Дом»?" to "csqtt0", Confirmations.swgRemove("csqtt0", 1, mine, "Дом").let { it.title to it.subtitle })
    }

    @Test
    fun `a copy brings its server's name`() {
        fun copy(server: String): ServerCopy {
            val data = """{"made_at":1766000000,"server":$server,"store":{"passwords":{}}}"""
            val sum = java.security.MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) }
            val file = JSONObject().put("product", com.csqtt.deploy.run.BackupSeal.PRODUCT).put("backup", 1).put("sha256", sum).put("data", data)
            return (ServerCopy.read(file.toString().toByteArray()) as ServerCopy.Read.Opened).copy
        }
        assertEquals("", copy("""{"host":"$host"}""").serverTitle)
        assertEquals(odd, copy(JSONObject().put("title", " $odd\n").toString()).serverTitle)
    }
}
