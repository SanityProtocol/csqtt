package com.csqtt.client.ui.routes

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.AppRoutingPresets
import com.csqtt.client.R
import com.csqtt.client.VpnPlan
import com.csqtt.client.appsOnlyListed
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.Seg
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.SheetStepBack
import com.csqtt.client.ui.components.SwitchRow
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.russianPlural
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.selectedApplicationsFirst
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.tunnel.HoldDraft
import com.csqtt.client.ui.tunnel.rememberProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** An installed app as the list shows it; its icon is read only when its row is on screen ([AppIcons]). */
internal data class AppItem(val name: String, val packageName: String, val isSystem: Boolean)

/**
 * M-102: the rows of «Приложения» — the system's apps only when asked for ([showSystem]) or chosen, filtered by the
 * search (name or package), the ones chosen first and the rest by name ([selectedApplicationsFirst]). [chosen] is the
 * choice as it stood when the order was last made: a tick does not move its row away under the finger.
 */
internal fun appsShown(apps: List<AppItem>, query: String, chosen: Set<String>, showSystem: Boolean): List<AppItem> {
    val q = query.trim()
    val listed = apps.filter { app ->
        (showSystem || !app.isSystem || app.packageName in chosen) &&
            (q.isEmpty() || app.name.contains(q, ignoreCase = true) || app.packageName.contains(q, ignoreCase = true))
    }
    return selectedApplicationsFirst(listed, chosen, { it.packageName }, { it.name })
}

/**
 * The phone's apps, read once a process: CSQTT and VK's own are never in a list (M-62). A device test names its own. One
 * read at a time: the sheet opened while «Маршруты» reads ahead ([readAppsAhead]) waits for that read, not a second.
 */
internal object InstalledApps {
    @Volatile
    var cached: List<AppItem>? = null

    @Synchronized
    fun read(context: Context): List<AppItem> = cached ?: run {
        val pm = context.packageManager
        val read = pm.getInstalledApplications(0).asSequence()
            .filter { it.packageName != context.packageName && it.packageName !in VpnPlan.DIRECT_PACKAGES }
            .map { AppItem(it.loadLabel(pm).toString(), it.packageName, (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0) }
            .toList()
        // a list a device test set meanwhile stands (the review's F5)
        cached ?: read.also { cached = it }
    }
}

/** The apps' list and icons go when the app's screens are out of sight (card p3-phone-2, R3: [CsqttApplication.onTrimMemory]). */
internal fun dropAppsRead() {
    InstalledApps.cached = null
    AppIcons.clear()
}

/** The icons of the rows on screen, kept for the next ones: at most [SIZE] of them, each drawn at 96 px. */
internal object AppIcons {
    private const val SIZE = 120
    private const val PX = 96
    private val cache = LruCache<String, ImageBitmap>(SIZE)

    /** The icon if it is kept, without reading it: a row draws it in its first frame. */
    fun kept(packageName: String): ImageBitmap? = cache.get(packageName)

    fun clear() = cache.evictAll()

    fun read(context: Context, packageName: String): ImageBitmap? = cache.get(packageName) ?: runCatching {
        context.packageManager.getApplicationIcon(packageName).toBitmap(PX, PX).asImageBitmap()
    }.getOrNull()?.also { cache.put(packageName, it) }
}

/** The rows «Приложения» shows at once on a tall screen: their icons are read ahead. */
private const val FIRST_ROWS = 12

/**
 * What «Приложения» shows first, read ahead when «Маршруты» opens, so the sheet has its rows and their icons when it opens
 * (the operator, 2026-12-10: «apps are loading with a slight delay»): the apps, once a process, and the icons of the first
 * rows as they stand with [chosen] first.
 */
internal suspend fun readAppsAhead(context: Context, chosen: Set<String>) = withContext(Dispatchers.IO) {
    val apps = InstalledApps.read(context)
    appsShown(apps, "", chosen, showSystem = false).take(FIRST_ROWS).forEach { AppIcons.read(context, it.packageName) }
}

/**
 * «Приложения» (the canvas, F-Apps; M-59, M-102, D24, M-61): «Всё через туннель», the mode, the search, the list with
 * the chosen first, VK's apps locked at its head, and «Готовые списки». The choice is stored on «Сохранить» and on any
 * other way of closing but «Отмена», as every sheet with a draft (B3's rule 4).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoutesAppsSheet(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val colors = Csq.colors
    val context = LocalContext.current.applicationContext
    val store = rememberProfileStore(profile)
    val owners = LocalOwners.current
    val nav = LocalNav.current
    val stored by store.routesView.collectAsStateWithLifecycle(initialValue = null)
    // the drafts, null until edited: the sheet shows what is stored until then
    var whiteDraft by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var blackDraft by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var whiteListDraft by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var allDraft by rememberSaveable { mutableStateOf<Boolean?>(null) }
    // what the drafts were made for: 0 the user's own rules, else the additions to a forced rule (1 «Всё, кроме», 2 «Только»)
    var draftsFor by rememberSaveable { mutableStateOf<Int?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var showSystem by rememberSaveable { mutableStateOf(false) }
    // the choice the order was made from: set when the sheet has its choice, on a mode change and on a search
    var orderedBy by rememberSaveable { mutableStateOf<List<String>?>(null) }
    val listState = rememberLazyListState()
    val apps by produceState<List<AppItem>?>(initialValue = InstalledApps.cached) {
        if (value == null) value = withContext(Dispatchers.IO) { InstalledApps.read(context) }
    }
    val vkNames by produceState(initialValue = emptyList<String>()) {
        value = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            VpnPlan.VK_PACKAGES.mapNotNull { pkg -> runCatching { pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString() }.getOrNull() }
        }
    }
    // Dion's app (the operator, 2026-12-11: «same as VK»): its own locked row, when installed
    val dionNames by produceState(initialValue = emptyList<String>()) {
        value = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            VpnPlan.DION_PACKAGES.mapNotNull { pkg -> runCatching { pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString() }.getOrNull() }
        }
    }

    val view = stored
    // a rule the owner forced (card p3-controls-app): the mode is theirs, their apps are behind one row and out of the list,
    // and what is ticked here is the user's own beside them
    val rule = view?.serverRule?.takeIf { view.forced }
    val serverApps = rule?.packages.orEmpty().toSet()
    val white = rule?.appsOnlyListed ?: whiteDraft ?: view?.appsWhitelist ?: false
    val black = blackDraft?.toSet() ?: (if (rule != null) view.added.blackApps.toSet() - serverApps else view?.blackApps.orEmpty())
    val whiteList = whiteListDraft?.toSet() ?: (if (rule != null) view.added.whiteApps.toSet() - serverApps else view?.whiteApps.orEmpty())
    val all = rule == null && (allDraft ?: view?.allApps ?: false)
    val chosen = if (white) whiteList else black
    LaunchedEffect(view != null, white, query) { if (view != null) orderedBy = chosen.toList() }

    val sheetFor = view?.let { if (rule == null) 0 else if (rule.appsOnlyListed) 2 else 1 }
    fun saveDrafts() {
        val now = stored ?: return
        val made = draftsFor ?: sheetFor ?: return
        if (made != 0) {
            val toWhite = made == 2
            val picked = (if (toWhite) whiteListDraft else blackDraft) ?: return
            // an app of the user's the owner lists too is not in the list here: it stays the user's
            val both = now.added.apps(toWhite).filter { it in serverApps }
            writeRoutes(owners.drafts, store, profile) { store.saveForcedAdditions { it.withApps(toWhite, (picked + both).distinct()) } }
            return
        }
        if (whiteDraft == null && blackDraft == null && whiteListDraft == null && allDraft == null) return
        val ownWhite = whiteDraft ?: now.appsWhitelist
        val ownBlack = blackDraft?.toSet() ?: now.blackApps
        val ownWhiteList = whiteListDraft?.toSet() ?: now.whiteApps
        val ownAll = allDraft ?: now.allApps
        if (ownWhite == now.appsWhitelist && ownBlack == now.blackApps && ownWhiteList == now.whiteApps && ownAll == now.allApps) return
        writeRoutes(owners.drafts, store, profile) { store.saveAppRules(ownWhite, ownBlack, ownWhiteList, ownAll) }
    }
    val save = { saveDrafts() }
    // the owner's mark comes or goes under the open sheet: what was ticked is stored where it was made, never in the other set
    LaunchedEffect(sheetFor) {
        val next = sheetFor ?: return@LaunchedEffect
        if (draftsFor != null && draftsFor != next) {
            saveDrafts()
            whiteDraft = null
            blackDraft = null
            whiteListDraft = null
            allDraft = null
        }
        draftsFor = next
    }
    HoldDraft(save)
    fun choose(next: Set<String>) {
        if (white) whiteListDraft = next.sorted() else blackDraft = next.sorted()
    }

    Sheet(
        onDismiss = {
            save()
            close()
        },
        title = stringResource(R.string.routes_apps), messages = owners.messages, lazy = true,
        subtitle = if (rule == null) null else stringResource(if (white) R.string.routes_forced_lead_tunnel else R.string.routes_forced_lead_direct),
    ) {
        if (view == null) return@Sheet
        // while the keyboard is up the sheet keeps the search, the count and the list alone: the block above would leave
        // the results a row or none (the review's F1; the operator, 2026-12-10: «3: only search + list»), and it comes
        // back when the keyboard goes — the keyboard's own search key puts it away. Read from where the keyboard is going,
        // not where it is: the block comes back as the keyboard starts to go, where it waited for the keyboard's animation
        // to end (the operator: «getting to the normal screen also with a slight delay»)
        val typing = WindowInsets.imeAnimationTarget.getBottom(LocalDensity.current) > 0
        // the sheet's own window: its field's focus is not the screen's under it
        val focus = LocalFocusManager.current
        // Back, ✕, a drag down and the scrim put the search away first, the list still filtered by what was typed; the
        // next one closes the sheet (the operator: «It should go back to the normal screen before I clicked on search»)
        SheetStepBack(typing) { focus.clearFocus() }
        if (!typing && rule != null) ForcedHead(ServerList.APPS, white, rule.packages.size) { nav.open(Routes.serverList(profile, ServerList.APPS)) }
        if (!typing && rule == null) SwitchRow(stringResource(R.string.routes_all_tunnel), all, { allDraft = it }, sub = stringResource(R.string.routes_all_apps_sub))
        Column(Modifier.alpha(if (all) 0.5f else 1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!typing && rule == null) Text(stringResource(R.string.routes_through), style = Type.label, color = colors.muted, modifier = Modifier.padding(start = 4.dp))
            if (!typing && rule == null) Seg(
                listOf(stringResource(R.string.routes_mode_except), stringResource(R.string.routes_mode_only)),
                if (white) 1 else 0, { whiteDraft = it == 1 },
            )
            // under the mode its list belongs to, and in view however far the list is scrolled (the operator, 2026-12-10:
            // «have the ready lists item on top so that users don't need to scroll»)
            if (!typing) PresetsRow(white, enabled = !all && apps != null, loading = apps == null && !all) {
                val installed = apps.orEmpty().mapTo(HashSet()) { it.packageName } - serverApps
                val merged = AppRoutingPresets.merge(chosen, AppRoutingPresets.load(context, white), installed)
                val added = merged.size - chosen.size
                if (added > 0) {
                    choose(merged)
                    // what was added stands with the rest of the choice, at the head of the list, in view at once — before
                    // «Сохранить» (the operator: «the selected must come on top even before pressing save»)
                    orderedBy = merged.toList()
                    // the list's start in the same layout as the new order: a lazy list keeps its first item in view by
                    // key, and a scroll asked after it would show the order shuffled round that item for a frame (the
                    // review's F2)
                    listState.requestScrollToItem(0)
                }
                owners.messages.show(
                    if (added > 0) russianPlural(context, R.plurals.routes_presets_added, added)
                    else context.getString(R.string.routes_presets_nothing),
                )
            }
            Field(
                label = "", value = query, onValueChange = { query = it }, placeholder = stringResource(R.string.routes_search),
                keyboard = KeyboardOptions(imeAction = ImeAction.Search), onDone = { focus.clearFocus() },
                trailing = { Icon(Icons.search, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted) },
            )
            // the count and its two actions on one line where they fit; on a narrow screen with a large font the actions
            // go under it, whole
            FlowRow(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(if (white) R.string.routes_picked_tunnel else R.string.routes_picked_direct, chosen.size),
                    style = Type.label, color = colors.muted, modifier = Modifier.padding(start = 4.dp),
                )
                Row {
                    TextBtn(stringResource(if (showSystem) R.string.routes_system_hide else R.string.routes_system_show), { showSystem = !showSystem })
                    TextBtn(stringResource(R.string.routes_clear_all), { choose(emptySet()) })
                }
            }
        }
        val listed = apps
        val shown = remember(listed, query, orderedBy, showSystem, serverApps) {
            listed?.let { all -> appsShown(if (serverApps.isEmpty()) all else all.filter { it.packageName !in serverApps }, query, orderedBy.orEmpty().toSet(), showSystem) }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(min = 120.dp)
                .clip(RoundedCornerShape(20.dp)).background(colors.surface),
        ) {
            if (vkNames.isNotEmpty() && query.isBlank()) {
                item(key = "vk", contentType = "vk") { VkRow(vkNames.joinToString(", "), direct = !white) }
            }
            if (dionNames.isNotEmpty() && query.isBlank()) {
                item(key = "dion", contentType = "vk") { VkRow(dionNames.joinToString(", "), direct = !white, sub = R.string.routes_dion_sub) }
            }
            when {
                shown == null -> item(key = "loading") { Note(stringResource(R.string.routes_apps_loading)) }
                shown.isEmpty() -> item(key = "none") { Note(stringResource(R.string.routes_apps_none)) }
                else -> items(shown, key = { it.packageName }, contentType = { "app" }) { app ->
                    AppRow(app, checked = app.packageName in chosen, enabled = !all) { on -> choose(if (on) chosen + app.packageName else chosen - app.packageName) }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                stringResource(R.string.action_save),
                {
                    save()
                    close()
                },
                kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp),
            )
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = Type.sub, color = Csq.colors.muted, modifier = Modifier.fillMaxWidth().padding(16.dp))
}

/** An app: its icon, read when the row is on screen, its name and package, and the box. */
@Composable
private fun AppRow(app: AppItem, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val colors = Csq.colors
    val context = LocalContext.current.applicationContext
    val icon by produceState(initialValue = AppIcons.kept(app.packageName), app.packageName) {
        if (value == null) value = withContext(Dispatchers.IO) { AppIcons.read(context, app.packageName) }
    }
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange)
            .alpha(if (enabled) 1f else 0.5f)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(colors.raised), contentAlignment = Alignment.Center) {
            icon?.let { Image(it, contentDescription = null, modifier = Modifier.size(28.dp)) }
        }
        Column(Modifier.weight(1f)) {
            Text(app.name, style = Type.body, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(app.packageName, style = Type.sub, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        CheckBox(checked)
    }
}

/** A box ticked or not at a row's end; the row is the control. [locked]: a choice shown, not made here. */
@Composable
internal fun CheckBox(checked: Boolean, locked: Boolean = false) {
    val colors = Csq.colors
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier.size(20.dp).clip(shape)
            .background(if (checked) (if (locked) colors.accent.copy(alpha = 0.45f) else colors.accent) else Color.Transparent)
            .then(if (checked) Modifier else Modifier.border(2.dp, colors.track, shape)),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) Icon(Icons.check, contentDescription = null, modifier = Modifier.size(14.dp), tint = colors.onAccent)
    }
}

/**
 * VK's apps (D24), and Dion's (card p3-dion, «same as VK»): always direct — the tunnel itself goes through their calls — so
 * locked: ticked in «Всё, кроме выбранных» (they are among those that go direct), not ticked in «Только выбранные» (they are
 * not among those that go through it). [sub]: the provider's line.
 */
@Composable
private fun VkRow(names: String, direct: Boolean, sub: Int = R.string.routes_vk_sub) {
    val colors = Csq.colors
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp).background(colors.raised).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KindMark(Icons.lock)
        Column(Modifier.weight(1f)) {
            Text(names, style = Type.body, color = colors.text)
            Text(stringResource(sub), style = Type.sub, color = colors.muted)
        }
        CheckBox(direct, locked = true)
    }
}

/**
 * «Готовые списки» (M-61, RU only in P3): the installed apps of the mode's list join the choice, the user's first. Above
 * the list, under the mode; [loading]: the installed apps are not read yet (under «Всё через туннель» the block around it
 * is faded already).
 */
@Composable
private fun PresetsRow(white: Boolean, enabled: Boolean, loading: Boolean, onClick: () -> Unit) {
    val colors = Csq.colors
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
            .then(if (enabled) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .then(if (loading) Modifier.alpha(0.5f) else Modifier)
            .padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.routes_presets), style = Type.body, color = colors.text)
            Text(stringResource(if (white) R.string.routes_presets_vpn else R.string.routes_presets_direct), style = Type.sub, color = colors.muted)
        }
        Icon(Icons.plus, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
    }
}
