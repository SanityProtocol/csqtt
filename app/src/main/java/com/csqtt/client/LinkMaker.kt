package com.csqtt.client

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * «Создать ссылку» (card p3-create-links; the operator's pick, 2026-12-26: «an icon in every field»): one press on a field's
 * «+» makes one link of the tab's kind — a VK Teams call as a guest, by a core of its own (`client -make-teams-link`), a VK
 * call of the phone's selected VK account (`client -make-vk-link`, card p3-vk-link), or a new room in the phone's selected
 * Dion account ([DionSession.extraRoom]). It runs above the screens, one at a time: a
 * sheet closed meanwhile loses nothing, because the link is in the connection's stored list before this says [State.Made].
 * An app killed meanwhile makes no link again by itself.
 */
internal object LinkMaker {
    enum class Why {
        /** No answer from this network. */
        NoAnswer,

        /** The provider asks to wait. */
        Wait,

        /** The provider refused. */
        Refused,

        /** Dion's sign-in has ended. */
        SignIn,

        /** VK did not take the phone's account: another is to be chosen. */
        Account,

        /** VK asks the account's owner to confirm it. */
        Confirm,

        /** Made, and not kept: a connection was deleted or added meanwhile. */
        Changed,
    }

    sealed interface Result {
        /** [tries]: how many times the core tried to connect before VK took the request. */
        data class Link(val link: String, val tries: Int = 1) : Result {
            override fun toString(): String = "Link"
        }

        data class None(val why: Why, val detail: String = "") : Result
    }

    sealed interface State {
        data object Idle : State
        data class Making(val profile: Int, val kind: LinkKind, val field: Int) : State

        /** Stored already: a sheet reads it from there ([take]); [field] says where it was asked for. Stands until the next press. */
        data class Made(val profile: Int, val kind: LinkKind, val field: Int, val link: String) : State {
            override fun toString(): String = "Made"
        }

        data class Failed(val profile: Int, val kind: LinkKind, val field: Int, val why: Why) : State
    }

    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = mutableState
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The making itself; a test puts a fake here. */
    internal var make: suspend (Context, LinkKind) -> Result = ::makeLink

    /** One link for [profile]'s [field] of [kind]'s tab; false while another is made. */
    fun start(context: Context, profile: Int, kind: LinkKind, field: Int): Boolean {
        val app = context.applicationContext
        val store = SettingsStore(app, ProfileScope.Fixed(profile))
        var epoch = 0
        return begin(
            profile, kind, field,
            making = {
                epoch = store.profileEpoch.first()
                make(app, kind)
            },
            keeping = { link -> store.addCallLink(link, epoch) },
        )
    }

    internal fun begin(profile: Int, kind: LinkKind, field: Int, making: suspend () -> Result, keeping: suspend (String) -> Boolean): Boolean {
        if (profile < 0) return false
        synchronized(this) {
            if (mutableState.value is State.Making) return false
            mutableState.value = State.Making(profile, kind, field)
        }
        scope.launch {
            val result = runCatching {
                making().let { if (it is Result.Link && !keeping(it.link)) Result.None(Why.Changed, "список подключений изменился") else it }
            }.getOrElse { Result.None(Why.NoAnswer, it.javaClass.simpleName) }
            when (result) {
                is Result.Link -> {
                    say(kind, if (result.tries > 1) "создана, попыток соединения: ${result.tries}" else "создана", false)
                    mutableState.value = State.Made(profile, kind, field, result.link)
                }
                is Result.None -> {
                    say(kind, "не создана: ${result.detail.ifEmpty { result.why.name }}", true)
                    mutableState.value = State.Failed(profile, kind, field, result.why)
                }
            }
        }
        return true
    }

    /** A failure is over: its field was edited, or its sheet was closed. */
    fun forget() {
        val seen = mutableState.value
        if (seen is State.Failed) mutableState.compareAndSet(seen, State.Idle)
    }

    /**
     * Links of the [stored] list a sheet has not shown yet ([seen]) — made while it was open, behind it, or before the process
     * was killed and the sheet's fields came back — go into its [tabs]: into the field «+» was pressed in, while that is
     * empty, else into the first empty one of the link's kind. A link the user cleared is in [seen], and stays cleared.
     */
    fun take(stored: List<String>, seen: MutableList<String>, tabs: Map<LinkKind, MutableList<String>>, asked: State) {
        val typed = tabs.values.flatten().map(String::trim)
        for (link in stored.filter { it !in seen }) {
            seen.add(link)
            if (link in typed) continue
            val kind = LinkKind.of(link)
            val fields = tabs.getValue(kind)
            val field = when (asked) {
                is State.Making -> asked.field.takeIf { asked.kind == kind }
                is State.Made -> asked.field.takeIf { asked.link == link }
                else -> null
            }
            val at = field?.takeIf { fields.getOrNull(it)?.isBlank() == true } ?: fields.indexOfFirst { it.isBlank() }
            if (at >= 0) fields[at] = link else fields.add(link)
        }
    }

    /** Where its «Логи» lines go (a test's list in its place): the line, whether it is an error. Never the link. */
    @Volatile
    internal var log: (String, Boolean) -> Unit = { line, error -> TunnelManager.updateLog("link_made", line, 30, error) }

    private fun say(kind: LinkKind, what: String, error: Boolean) =
        log(
            when (kind) {
                LinkKind.Dion -> "[DION] Комната для ссылки $what"
                LinkKind.Teams -> "[VK TEAMS] Ссылка $what"
                LinkKind.Vk -> "[VK] Ссылка $what"
            },
            error,
        )

    private suspend fun makeLink(app: Context, kind: LinkKind): Result = when (kind) {
        LinkKind.Teams -> LinkCore.Teams.make(app)
        LinkKind.Dion -> when (val room = DionSession.extraRoom(SettingsStore(app).dionKeep())) {
            is DionSession.Room.Made -> Result.Link(DionApi.link(room.slug))
            DionSession.Room.NoAnswer -> Result.None(Why.NoAnswer, "Dion не ответил")
            DionSession.Room.Refused -> Result.None(Why.Refused, "Dion отказал")
            DionSession.Room.Lost -> Result.None(Why.SignIn, "вход в Dion закончился")
        }
        LinkKind.Vk -> {
            val store = SettingsStore(app)
            val key = store.vkSelectedAccount.first()
            vkCall({ store.callsVkToken(key) }, { store.freshVkToken(key) }) { LinkCore.Vk.make(app, accountBootstrapLine(it, store.vkDeviceId())) }
        }
    }

    /**
     * A call of the phone's VK account, asked for once ([ask]) with the token [calls] gives. VK's word that it does not take
     * the account marks nothing by itself: a signed-in one is asked for its [ordinary] token, and that answer decides, as it
     * does for a run.
     */
    internal suspend fun vkCall(
        calls: suspend () -> SettingsStore.FreshToken?,
        ordinary: suspend () -> SettingsStore.FreshToken,
        ask: suspend (String) -> Result,
    ): Result {
        val fresh = calls()
        val token = when (fresh) {
            is SettingsStore.FreshToken.Minted -> fresh.token
            is SettingsStore.FreshToken.Held -> fresh.token
            is SettingsStore.FreshToken.Refused -> return Result.None(Why.Account, "аккаунт VK не выбран или вход в него закончился")
            is SettingsStore.FreshToken.Unavailable -> return Result.None(Why.NoAnswer, fresh.reason)
            null -> return Result.None(Why.Refused, "сайт звонков VK не дал токен")
        }
        val result = ask(token)
        if (result !is Result.None || result.why != Why.Account || fresh !is SettingsStore.FreshToken.Minted) return result
        return if (ordinary() is SettingsStore.FreshToken.Refused) result else result.copy(why = Why.Refused)
    }
}

/** The core that makes one link and ends (main.rs `run_make_teams_link`, `run_make_vk_link`): its one [event]. */
internal enum class LinkCore(private val flag: String, event: String, private val isLink: (String) -> Boolean) {
    Teams("-make-teams-link", "TEAMS_LINK", CallLinks::isTeams),

    /** The link is the call's hash, as a pasted VK link is stored. */
    Vk("-make-vk-link", "VK_LINK", { it.length in 16..128 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' } });

    private val prefix = "__CSQTT_EVENT__|$event|"

    /** [stdin]: the core's first line, the account of a VK link. */
    suspend fun make(app: Context, stdin: String? = null): LinkMaker.Result = withContext(Dispatchers.IO) {
        val binary = File(app.applicationInfo.nativeLibraryDir, CsqttConstants.Tunnel.BINARY_NAME)
        val deviceKey = runCatching { SettingsStore(app).deviceKey() }.getOrDefault("")
        val process = runCatching {
            ProcessBuilder(binary.absolutePath, flag).directory(app.filesDir).redirectErrorStream(true).apply {
                environment()["LD_LIBRARY_PATH"] = app.applicationInfo.nativeLibraryDir
                environment()[CsqttConstants.Tunnel.PROCESS_ENV_EVENTS] = "1"
                environment().putAll(coreSecretEnv("", emptyList(), deviceKey))
                environment().putAll(coreLocaleEnv(android.os.LocaleList.getDefault().toLanguageTags()))
            }.start()
        }.getOrElse { return@withContext LinkMaker.Result.None(LinkMaker.Why.Refused, "ядро не запустилось") }
        stdin?.let { line -> runCatching { process.outputStream.use { it.write("$line\n".toByteArray(Charsets.UTF_8)) } } }
        // its few lines fit the pipe: read once it has ended, as the links' check is
        val ended = runCatching { process.waitFor(CAP_S, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!ended) {
            process.destroyForcibly()
            runCatching { process.waitFor(2, TimeUnit.SECONDS) }
        }
        runCatching { process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines -> lines.firstNotNullOfOrNull(::read) } }.getOrNull()
            ?: LinkMaker.Result.None(LinkMaker.Why.NoAnswer, "ядро не ответило")
    }

    /** One line of the core's: its answer, or null for any other line. */
    internal fun read(line: String): LinkMaker.Result? {
        if (!line.startsWith(prefix)) return null
        val json = runCatching { JSONObject(line.removePrefix(prefix)) }.getOrNull() ?: return null
        val link = json.optString("link")
        val tries = json.optInt("tries", 1)
        if (isLink(link)) return LinkMaker.Result.Link(link, tries)
        val why = when (json.optString("why")) {
            "no_answer" -> LinkMaker.Why.NoAnswer
            "wait" -> LinkMaker.Why.Wait
            "account" -> LinkMaker.Why.Account
            "confirm" -> LinkMaker.Why.Confirm
            else -> LinkMaker.Why.Refused
        }
        return LinkMaker.Result.None(why, json.optString("detail") + if (tries > 1) "; попыток соединения: $tries" else "")
    }

    private companion object {
        /** The core answers by 25 s: a guest's call 20 and its hang-up 4; a VK call is one request of 15 s, begun within 10 (vk_web.rs `until_sent`). */
        const val CAP_S = 30L
    }
}
