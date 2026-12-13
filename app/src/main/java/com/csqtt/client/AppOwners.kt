package com.csqtt.client

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/**
 * What outlives the screens (APP-PLAN §4.2 rules 8 and 9), made once with the process: work the user started runs in an
 * owner here, its state a StateFlow the screens only draw, and a question for the user stays in [questions] until it is
 * answered. The deploy's owner is here since P3 B4a; the hash-check, VK sign-in, ping and notice owners join with their
 * screens' cards.
 */
internal class AppOwners(context: Context) {
    val questions = Questions()
    val messages = Messages()
    val refusals = Refusals()
    val drafts = Drafts()
    val deploy = DeployOwner.of(context, questions)
}

/**
 * What a screen holds and has not stored yet: a field of the tunnel form being typed (stored when it is left), a
 * sheet's draft (stored when it closes). «Переподключить» reads the store for the user, so it first asks every holder
 * to store what it has and waits for those writes ([storeAll]): a tap right after typing — the keyboard put away, the
 * field still focused — reconnected with what the store held, and the typed value came with the field's next leaving,
 * as one more change to apply (card p3-apply-bar, the review's F1).
 */
internal class Drafts {
    // the main thread's alone: holders come and go with what is composed
    private val holders = LinkedHashMap<Any, () -> Unit>()
    private val writes = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Job, Boolean>())

    /** [commit] stores what its holder has, as it does when the holder is left; held until [release] of the same [key]. */
    fun hold(key: Any, commit: () -> Unit) {
        holders[key] = commit
    }

    fun release(key: Any) {
        holders.remove(key)
    }

    /** A draft's write, on [scope] (the app's: it outlives the screen): [storeAll] waits for the ones under way. */
    fun write(scope: CoroutineScope, block: suspend () -> Unit): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        writes += job
        job.invokeOnCompletion { writes -= job }
        job.start()
        return job
    }

    /** Every holder stores what it has, and the store has taken it — and every draft's write begun before — on return. */
    suspend fun storeAll() {
        holders.values.toList().forEach { it() }
        writes.toList().joinAll()
    }
}

/** What was asked and refused for a profile's settings: «Туннель» says it in the line over the form. */
internal enum class RefusalKind { Reconnect, Pick }

/** A profile's settings refused something asked of them ([kind]): «Туннель» marks what [profile]'s form lacks. */
internal data class Refusal(val profile: Int, val id: Long, val kind: RefusalKind)

/**
 * Where a refusal for a profile's settings is kept until «Туннель» has taken it: «Переподключить» sits in the shell,
 * and with settings a start would refuse it opens the form on what is missing (the operator, 2026-11-28: «Keep the
 * tunnel, show what is missing»); a pick that would move the tunnel onto such a profile is not made — «Открыть» of a
 * list's message does the same, and «Сменить» raises its refusal here too (2026-11-29). [Refusal.id] tells one
 * refusal from the next, of the same profile too, and from one a screen made again has already taken.
 */
internal class Refusals(private val id: () -> Long = { System.nanoTime() }) {
    private val last = MutableStateFlow<Refusal?>(null)
    val current: StateFlow<Refusal?> = last.asStateFlow()

    fun refuse(profile: Int, kind: RefusalKind) {
        last.value = Refusal(profile, id(), kind)
    }

    /**
     * «Туннель» has taken the refusal [id], and it is kept no longer: left here, a screen made anew in the same process
     * — the app swiped away under a running tunnel and opened again — took it once more for whatever profile stood in
     * that slot by then. One raised since stays.
     */
    fun taken(id: Long) = last.update { if (it?.id == id) null else it }
}

/** Where a question is answered: the tab its badge sits on. */
internal enum class QuestionPlace { Home, Tunnel, Server }

/**
 * A question the app cannot go on without (a deploy choice, a changed host key): [id] names it in its owner. [text] is
 * its second line where it is drawn as a card («Главная», «Логи»), [action] the card's button. [tone]: something went
 * wrong — drawn with the alert mark in that colour (§0 item 26, change 3); null: a choice, with its «?».
 */
internal data class Question(
    val id: String, val place: QuestionPlace, val title: String, val text: String = "", val action: String = "", val tone: Tone? = null,
    /** The notification's two rows where the VPS is its header and named once (card p3-notices-look); null: [title], [text]. */
    val notice: Pair<String, String>? = null,
)

/**
 * Rule 9: a question lives here from the moment its owner asks until it is answered or no longer stands, whatever screen
 * is open. The tab's badge, the cards on «Главная» and «Логи» and the notification all read [pending].
 */
internal class Questions {
    private val asked = MutableStateFlow<List<Question>>(emptyList())
    val pending: StateFlow<List<Question>> = asked.asStateFlow()

    /** Asks, or replaces the question of the same [Question.id]: an owner asks one thing at a time under one id. */
    fun ask(question: Question) = asked.update { list -> list.filterNot { it.id == question.id } + question }

    fun settle(id: String) = asked.update { list -> list.filterNot { it.id == id } }
}

/** A short message over the tab bar; [until] is when its time is up, on its owner's clock. */
internal class Message(val id: Long, val text: String, val action: String?, internal val onAction: (() -> Unit)?, val until: Long)

/**
 * The app's short messages (M-90's rule, kept): one at a time, a new one takes the place of the one shown. A message
 * confirms what the user just did; a result they rely on is never only here (rule 8). Its time runs from when it was
 * raised, whatever draws it: one nobody saw in time is not shown hours later, at the next opening of the app. The clock is
 * elapsedRealtime, which runs on in deep sleep (P3 B6b-2, B0's carry: nanoTime stands still there, and a message raised
 * before a sleep came back after it).
 */
internal class Messages(private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private val shown = MutableStateFlow<Message?>(null)
    val current: StateFlow<Message?> = shown.asStateFlow()
    private val ids = java.util.concurrent.atomic.AtomicLong()

    fun show(text: String, action: String? = null, onAction: (() -> Unit)? = null) {
        val life = if (action != null) WITH_ACTION_MS else PLAIN_MS
        shown.value = Message(ids.incrementAndGet(), text, action, onAction, until = now() + life)
    }

    /** How long [message] may still be shown, in milliseconds; 0 when its time is up. */
    fun remaining(message: Message): Long = (message.until - now()).coerceAtLeast(0)

    /** Only the message [id] names goes: one shown after it stays. */
    fun dismiss(id: Long) = shown.update { if (it?.id == id) null else it }

    fun act(id: Long) {
        val message = shown.value?.takeIf { it.id == id } ?: return
        dismiss(id)
        message.onAction?.invoke()
    }

    private companion object {
        const val PLAIN_MS = 4_000L
        const val WITH_ACTION_MS = 8_000L
    }
}
