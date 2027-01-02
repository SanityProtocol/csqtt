package com.csqtt.client

import com.csqtt.deploy.inspect.InstallState
import com.csqtt.deploy.inspect.Owner
import com.csqtt.deploy.plan.Action
import com.csqtt.deploy.plan.Contest
import com.csqtt.deploy.plan.Entry

/** One server of «Какой сервер оставить?». [action]: what keeps it, null for one the app cannot start ([line] says why). */
internal data class KeepRow(val key: String, val title: String, val clients: String?, val line: String, val action: Action?,
    /** It works, and nothing else starts on its port: kept as it is, with nothing to run. */
    val settled: Boolean = false)

/**
 * Two servers or more on one port (card p3-move-twice; engine: [Contest]). Which one works is asked once, with each one's
 * clients: from the list's notice, and from whatever would start one of them. The others are switched off, nothing of them is
 * deleted, and the same question turns it round.
 */
internal object KeepChoice {
    /** What starts a server, as its offers have it: ours again or back, a stock one by moving it. */
    private val STARTS = listOf(Action.RESTART, Action.START, Action.RESTORE, Action.UPDATE, Action.REPAIR, Action.UPDATE_FROM_21)

    /** These two are run at once: nothing but which server works changes. The rest ask in their own words after the choice. */
    fun atOnce(action: Action): Boolean = action == Action.RESTART || action == Action.START

    /** [action] of [entry] starts a server another one shares the port with: the choice comes first. */
    fun asks(box: ServerBox, entry: Entry, action: Action): Boolean =
        action in STARTS && Contest.rivals(entry.installation, box.classification).isNotEmpty()

    /** The list's notices: a group each, by the key of its first server. */
    fun notices(box: ServerBox): List<Pair<String, Int>> = Contest.groups(box.classification).map { it.first().name to it.size }

    /** The servers to choose from: [key]'s, and every other on its port. Empty once there is nothing to choose. */
    fun rows(box: ServerBox, views: List<InstanceView>, key: String): List<KeepRow> {
        val install = box.entries.firstOrNull { it.installation.name == key }?.installation ?: return emptyList()
        val rivals = Contest.rivals(install, box.classification).ifEmpty { return emptyList() }
        val group = Contest.groups(box.classification).firstOrNull { group -> group.any { it in rivals } }.orEmpty() + rivals + install
        return views.filter { it.entry.installation in group }.map { row(box, it) }
    }

    private fun row(box: ServerBox, view: InstanceView): KeepRow {
        val install = view.entry.installation
        val action = STARTS.firstOrNull { a -> view.entry.offers.any { it.action == a } }
        val works = if (install.state == InstallState.RUNNING) listOfNotNull("работает", install.uptimeSeconds?.let(ServerTexts::uptime)).joinToString(" ")
        else "сейчас не работает"
        val settled = install.state == InstallState.RUNNING && Contest.rivals(install, box.classification).isEmpty()
        return KeepRow(
            view.key, view.title, install.clients?.let { "$it ${ServerTexts.plural(it, "клиент", "клиента", "клиентов")}" },
            listOfNotNull(
                works,
                "обновится до ${box.carried}".takeIf { action != null && !settled && install.owner != Owner.OURS },
                "число клиентов не прочиталось".takeIf { install.clients == null },
                view.note.takeIf { action == null },
            ).joinToString(" · "),
            action,
            settled,
        )
    }
}
