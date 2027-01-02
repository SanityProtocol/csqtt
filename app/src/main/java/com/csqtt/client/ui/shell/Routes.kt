package com.csqtt.client.ui.shell

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import com.csqtt.client.AppOwners
import com.csqtt.client.SettingsStore
import com.csqtt.client.ui.profiles.AddProfileSheet
import com.csqtt.client.ui.profiles.LinkImportDialog
import com.csqtt.client.ui.profiles.ProfileDeleteDialog
import com.csqtt.client.ui.profiles.ProfileRenameDialog
import com.csqtt.client.ui.profiles.ProfilesSheet
import com.csqtt.client.ui.profiles.QrScanner
import com.csqtt.client.ui.profiles.SubCertChangedDialog
import com.csqtt.client.ui.profiles.SubDeleteDialog
import com.csqtt.client.ui.profiles.SubEditSheet
import com.csqtt.client.ui.profiles.SubImportSheet
import com.csqtt.client.ui.routes.RoutesAppsSheet
import com.csqtt.client.ui.routes.RoutesListSheet
import com.csqtt.client.ui.routes.RuListDialog
import com.csqtt.client.ui.routes.RulesTransferSheet
import com.csqtt.client.ui.routes.CopyRulesSheet
import com.csqtt.client.ui.routes.ServerListSheet
import com.csqtt.client.ui.server.CreateSecretsSheet
import com.csqtt.client.ui.settings.AboutScreen
import com.csqtt.client.ui.settings.BackupSheet
import com.csqtt.client.ui.settings.LicenceScreen
import com.csqtt.client.ui.settings.LicencesScreen
import com.csqtt.client.ui.settings.MonitorSheet
import com.csqtt.client.ui.settings.ProxyGuideSheet
import com.csqtt.client.ui.settings.ProxyInfoSheet
import com.csqtt.client.ui.settings.ProxyPasswordDialog
import com.csqtt.client.ui.settings.RestoreConfirmDialog
import com.csqtt.client.ui.settings.SettingsScreen
import com.csqtt.client.ui.settings.WhatsNewSheet
import com.csqtt.client.ui.settings.WifiAddDialog
import com.csqtt.client.ui.settings.WifiRulesSheet
import com.csqtt.client.ui.server.HostKeyDialog
import com.csqtt.client.ui.server.InstanceDetailsSheet
import com.csqtt.client.ui.server.PanelAccessSheet
import com.csqtt.client.ui.server.ServerCertSheet
import com.csqtt.client.ui.server.JournalSheet
import com.csqtt.client.ui.server.LoginKeyDialog
import com.csqtt.client.ui.server.RunConfirm
import com.csqtt.client.ui.server.RunLogSheet
import com.csqtt.client.ui.server.SshKeysSheet
import com.csqtt.client.ui.server.VpsDeleteDialog
import com.csqtt.client.ui.server.VpsListSheet
import com.csqtt.client.ui.server.ServerRenameDialog
import com.csqtt.client.ui.server.VpsRenameDialog
import com.csqtt.client.ui.share.ShareAskDialog
import com.csqtt.client.ui.share.ShareSetupScreen
import com.csqtt.client.ui.share.ShareSheet
import com.csqtt.client.ui.tunnel.HashesSheet
import com.csqtt.client.ui.tunnel.InfoDialog
import com.csqtt.client.ui.tunnel.RiskDialog
import com.csqtt.client.ui.tunnel.TurnSubnetsSheet
import com.csqtt.client.ui.tunnel.VkAccountsSheet
import com.csqtt.client.ui.tunnel.VkTokenSheet
import com.csqtt.client.ui.tunnel.VkSignInDialog
import com.csqtt.client.ui.tunnel.ServerVkMoveSheet
import com.csqtt.client.ui.tunnel.ServerVkPasteSheet
import com.csqtt.client.ui.tunnel.DionAccountsSheet
import com.csqtt.client.ui.tunnel.DionSignInDialog
import com.csqtt.client.ui.tunnel.ServerDionMoveSheet
import com.csqtt.client.ui.tunnel.ServerDionPasteSheet
import com.csqtt.client.ui.tunnel.ServerDionRemoveDialog
import com.csqtt.client.ui.tunnel.ServerVkRemoveDialog
import java.util.UUID

/** What the screens are given at the root, composed once: where the user is, the store, and what outlives the screens. */
internal val LocalNav = staticCompositionLocalOf<NavModel> { error("no NavModel") }
internal val LocalStore = staticCompositionLocalOf<SettingsStore> { error("no SettingsStore") }
internal val LocalOwners = staticCompositionLocalOf<AppOwners> { error("no AppOwners") }

/**
 * The overlays the shell can show, by route. The shell draws them at the root, outside the tabs (U6): an open sheet or
 * dialog is the same one on every tab and after a profile change. Each card adds its routes here.
 */
internal object Routes {
    const val LINK_IMPORT = "link-import"
    const val PROFILES = "profiles"
    const val ADD_PROFILE = "add-profile"
    const val PROFILE_RENAME = "profile-rename"
    const val PROFILE_DELETE = "profile-delete"
    const val QR_SCANNER = "qr-scanner"
    const val SUB_IMPORT = "sub-import"
    const val SUB_EDIT = "sub-edit"
    const val SUB_DELETE = "sub-delete"
    const val SUB_CERT = "sub-cert"
    const val HASHES = "hashes"
    const val VK_ACCOUNTS = "vk-accounts"
    const val VK_TOKEN = "vk-token"
    const val VK_SIGN_IN = "vk-sign-in"
    // «Аккаунт VK сервера» (card p3-vk-server-calls): paste, «Перенести», «Убрать»
    const val SERVER_VK_PASTE = "server-vk-paste"
    const val SERVER_VK_MOVE = "server-vk-move"
    const val SERVER_VK_REMOVE = "server-vk-remove"
    // «Аккаунт Dion сервера» (card p3-dion): the sign-in for the server, paste, «Перенести», «Убрать»
    const val DION_SIGN_IN = "dion-sign-in"
    const val SERVER_DION_PASTE = "server-dion-paste"
    const val SERVER_DION_MOVE = "server-dion-move"
    const val SERVER_DION_REMOVE = "server-dion-remove"
    // «Аккаунты Dion» (card p3-dion-account): the phone's Dion accounts and an own server's
    const val DION_ACCOUNTS = "dion-accounts"

    const val TURN_SUBNETS = "turn-subnets"
    const val RISK = "risk"
    const val INFO = "info"
    const val VPS_LIST = "vps-list"
    const val VPS_RENAME = "vps-rename"
    const val SERVER_RENAME = "server-rename"
    const val SERVER_CERT = "server-cert"
    const val VPS_DELETE = "vps-delete"
    const val SSH_KEYS = "ssh-keys"
    const val HOST_KEY = "host-key"
    const val INSTANCE_DETAILS = "instance-details"
    const val PANEL_ACCESS = "panel-access"
    const val RUN_CONFIRM = "run-confirm"
    const val CREATE_SECRETS = "create-secrets"
    const val LOGIN_KEY = "login-key"
    const val RUN_LOG = "run-log"
    const val JOURNAL = "journal"
    const val ROUTES_APPS = "routes-apps"
    const val ROUTES_LIST = "routes-list"
    const val RULES_TRANSFER = "rules-transfer"
    const val RU_LIST = "ru-list"
    const val SERVER_LIST = "server-list"
    const val COPY_RULES = "copy-rules"
    // «Настройки» (B6a-2): the shell's screen, and its Wi-Fi sheet with «Добавить вручную»
    const val SETTINGS = "settings"
    const val WIFI_RULES = "wifi-rules"
    const val WIFI_ADD = "wifi-add"
    // «Импорт и экспорт настроек» (B6a-3) and its restore question
    const val BACKUP = "backup"
    const val RESTORE_CONFIRM = "restore-confirm"
    const val WHATS_NEW = "whats-new"
    const val ABOUT = "about"
    const val LICENCES = "licences"
    const val LICENCE = "licence"
    const val MONITOR = "monitor"
    // S9 (card p3-b8-notices): «Сообщения от сервера», from Home's card and its header icon, and from the notification
    const val MESSAGES = "messages"
    // «Раздать VPN» (card p3-share-screens): the set-up, the sheet, the questions
    const val SHARE_SETUP = "share-setup"
    const val SHARE = "share"
    const val SHARE_ASK = "share-ask"

    // «Только прокси» (card p3-proxy-screens): its «?», its guide, «Новый пароль»
    const val PROXY_INFO = "proxy-info"
    const val PROXY_GUIDE = "proxy-guide"
    const val PROXY_PASSWORD = "proxy-password"

    /** A run's question that is no offer of an installation's: «Создать новый», and «Исправить» a problem of the box. */
    const val CONFIRM_CREATE = "create"
    const val CONFIRM_FIX = "fix"

    /** «Какой сервер оставить?»: the target is one of the servers on the port (card p3-move-twice). */
    const val CONFIRM_KEEP = "keep"

    /** A swgPanel server's, through its panel (card p3-swg-actions): the target is its interface. */
    const val CONFIRM_SWG_RESTART = "swg-restart"
    const val CONFIRM_SWG_REMOVE = "swg-remove"

    /** A csqtt:// link waiting for the user's answer (M-70, M-71), by the id [PendingLink] keeps it under. */
    fun linkImport(id: String) = Dest(LINK_IMPORT, Layer.Dialog, id)

    /**
     * «Профили»: every profile and subscription. [look]: opened from «Туннель» — a tap on a row shows that profile there
     * and picks nothing; kept in the route, so the sheet is the same one after the process was killed.
     */
    fun profiles(look: Boolean = false) = Dest(PROFILES, Layer.Sheet, if (look) LOOK else "")

    private const val LOOK = "look"

    fun addProfile() = Dest(ADD_PROFILE, Layer.Sheet)
    fun profileRename(profile: Int) = Dest(PROFILE_RENAME, Layer.Dialog, profile.toString())
    fun profileDelete(profile: Int) = Dest(PROFILE_DELETE, Layer.Dialog, profile.toString())

    /** The scanner is a window of its own over the sheet it was opened from. */
    fun qrScanner() = Dest(QR_SCANNER, Layer.Dialog)

    fun subImport() = Dest(SUB_IMPORT, Layer.Sheet)

    // a subscription is named in the saved state by its key, never by its URL, which may carry its access token
    fun subEdit(url: String) = Dest(SUB_EDIT, Layer.Sheet, subscriptionKey(url))
    fun subDelete(url: String) = Dest(SUB_DELETE, Layer.Dialog, subscriptionKey(url))
    fun subCert(url: String) = Dest(SUB_CERT, Layer.Dialog, subscriptionKey(url))

    // «Туннель»'s sheets and questions (B3) are a profile's: each carries the profile it was opened for, so that it
    // reads and writes that one whatever is opened behind it
    /** «Ссылки на звонки» of [profile], on [kind]'s tab where a «Главная» stop asks for one (card p3-phone-2, D6). */
    fun hashes(profile: Int, kind: com.csqtt.client.LinkKind? = null) = Dest(HASHES, Layer.Sheet, if (kind == null) "$profile" else "$profile|${kind.key}")
    fun vkAccounts(profile: Int) = Dest(VK_ACCOUNTS, Layer.Sheet, profile.toString())

    /** «Токен VK»: the token's field alone, from «Токен» beside «Войти в VK» (card p3-vk-phone-account). */
    fun vkToken(profile: Int) = Dest(VK_TOKEN, Layer.Sheet, profile.toString())

    /** The sign-in is a window of its own: VK's page needs the height and the keyboard. */
    fun vkSignIn(profile: Int) = Dest(VK_SIGN_IN, Layer.Dialog, profile.toString())

    /** A sign-in's argument: the profile it is for (null for one that names none). */
    fun vkSignInArg(arg: String): Int? = arg.substringBefore('|').toIntOrNull()

    /** «Войти в VK» for [profile]'s server (card p3-vk-server-calls, D2): its session goes to the server only. */
    fun vkSignInForServer(profile: Int) = Dest(VK_SIGN_IN, Layer.Dialog, "$profile|server")

    /** Whether a sign-in's argument is one FOR the server. */
    fun vkSignInIsForServer(arg: String): Boolean = arg.substringAfter('|', "") == "server"

    fun serverVkPaste(profile: Int) = Dest(SERVER_VK_PASTE, Layer.Sheet, profile.toString())
    fun serverVkMove(profile: Int) = Dest(SERVER_VK_MOVE, Layer.Sheet, profile.toString())
    fun serverVkRemove(profile: Int) = Dest(SERVER_VK_REMOVE, Layer.Dialog, profile.toString())
    fun dionSignIn(profile: Int) = Dest(DION_SIGN_IN, Layer.Dialog, profile.toString())

    /** «Войти в Dion» for the PHONE (card p3-dion-account, A1): the same page, its session kept on the phone. */
    fun dionSignInForPhone(profile: Int) = Dest(DION_SIGN_IN, Layer.Dialog, "$profile|phone")

    /** Whether a Dion sign-in's argument is the phone's own. */
    fun dionSignInIsForPhone(arg: String): Boolean = arg.substringAfter('|', "") == "phone"

    fun dionAccounts(profile: Int) = Dest(DION_ACCOUNTS, Layer.Sheet, profile.toString())
    fun serverDionPaste(profile: Int) = Dest(SERVER_DION_PASTE, Layer.Sheet, profile.toString())
    fun serverDionMove(profile: Int) = Dest(SERVER_DION_MOVE, Layer.Sheet, profile.toString())
    fun serverDionRemove(profile: Int) = Dest(SERVER_DION_REMOVE, Layer.Dialog, profile.toString())
    fun turnSubnets(profile: Int) = Dest(TURN_SUBNETS, Layer.Sheet, profile.toString())

    /** The warning before a mode or a transport is taken: [kind] of RiskKind, and the [value] asked for (U4). */
    fun risk(profile: Int, kind: String, value: String) = Dest(RISK, Layer.Dialog, "$profile|$kind|$value")

    /** What a setting's choices mean: [topic] of InfoTopic. */
    fun info(topic: String) = Dest(INFO, Layer.Dialog, topic)

    // «Сервер»'s sheets and questions (B4a) carry the VPS record they are about, by its index
    fun vpsList() = Dest(VPS_LIST, Layer.Sheet)
    fun vpsRename(vps: Int) = Dest(VPS_RENAME, Layer.Dialog, vps.toString())

    /** «Переименовать» of a server of VPS [vps]: [key] in its list, or the interface of one on its swgPanel node ([onPanel]). */
    fun serverRename(vps: Int, key: String, onPanel: Boolean = false) = Dest(SERVER_RENAME, Layer.Dialog, "$vps|${if (onPanel) "swg" else "own"}|$key")

    /** «Сертификат панели» of server [key] in the list of VPS [vps]. */
    fun serverCert(vps: Int, key: String) = Dest(SERVER_CERT, Layer.Sheet, "$vps|$key")
    fun vpsDelete(vps: Int) = Dest(VPS_DELETE, Layer.Dialog, vps.toString())

    /** «Ключ SSH» of the access form of [target]: a record's index, or DeployOwner.NEW_VPS for a VPS not stored yet. */
    fun sshKeys(target: String) = Dest(SSH_KEYS, Layer.Sheet, target)

    /** D1's question about VPS [vps]: it is in the saved navigation, so it is asked again after the process died. */
    fun hostKey(vps: Int) = Dest(HOST_KEY, Layer.Dialog, vps.toString())

    /** «Подробнее» of the installation [key] names in the list of VPS [vps]. */
    fun instanceDetails(vps: Int, key: String) = Dest(INSTANCE_DETAILS, Layer.Sheet, "$vps|$key")

    /** «Доступ к панели» of a server: its address, login and password. */
    fun panelAccess(vps: Int, key: String) = Dest(PANEL_ACCESS, Layer.Sheet, "$vps|$key")

    /**
     * The question before a run on VPS [vps] (B4b-1): [kind] is the engine's action by its name, or [CONFIRM_CREATE],
     * or [CONFIRM_FIX]; [target] the installation's key in the list (the problem's code for a fix); [seed] the draw of
     * the instance a move becomes. A removal's question is a dialog, the rest a sheet.
     */
    fun runConfirm(vps: Int, kind: String, target: String = "", seed: Long = 0) =
        Dest(RUN_CONFIRM, if (kind.startsWith("REMOVE") || kind == CONFIRM_SWG_REMOVE) Layer.Dialog else Layer.Sheet, "$vps|$kind|$target|$seed")

    /** «Вход без пароля» ([on]) or «Отключить вход без пароля» of VPS [vps] (P3 B4b-2). */
    fun loginKey(vps: Int, on: Boolean) = Dest(LOGIN_KEY, Layer.Dialog, "$vps|${if (on) "on" else "off"}")

    /** «Пароли сервера» of «Создать новый» on VPS [vps] (F-DeploySecrets): over the form, in memory alone. */
    fun createSecrets(vps: Int) = Dest(CREATE_SECRETS, Layer.Sheet, vps.toString())

    /** «Журнал» of the run that ended on VPS [vps]: the lines its card kept. */
    fun runLog(vps: Int) = Dest(RUN_LOG, Layer.Sheet, vps.toString())

    /** «Журнал» of an installation: what DeployOwner is reading for it. */
    fun journal() = Dest(JOURNAL, Layer.Sheet)

    // «Маршруты»'s sheets and dialogs (B5a) are a profile's, as «Туннель»'s: each carries the profile it was opened for
    fun routesApps(profile: Int) = Dest(ROUTES_APPS, Layer.Sheet, profile.toString())
    fun routesList(profile: Int, ips: Boolean) = Dest(ROUTES_LIST, Layer.Sheet, "$profile|${if (ips) "ips" else "domains"}")
    fun rulesTransfer(profile: Int) = Dest(RULES_TRANSFER, Layer.Sheet, profile.toString())

    /** «Список RU доменов»: what it is, and the whole list on GitHub. */
    fun ruList() = Dest(RU_LIST, Layer.Dialog)
    /** B5b: a list of [profile]'s server's rule, to read: [kind] is one of [com.csqtt.client.ui.routes.ServerList]'s. */
    fun serverList(profile: Int, kind: String) = Dest(SERVER_LIST, Layer.Sheet, "$profile|$kind")
    fun copyRules(profile: Int) = Dest(COPY_RULES, Layer.Sheet, profile.toString())

    /** The sheets and dialogs that are parts of a screen: they close with it when a tab is shown (NavModel.select). */
    val screenParts = setOf(WIFI_RULES, WIFI_ADD, BACKUP, WHATS_NEW, MONITOR, PROXY_INFO, PROXY_GUIDE, PROXY_PASSWORD)

    /** «Настройки»: a screen over the tabs, opened by the header's gear. */
    fun settings() = Dest(SETTINGS, Layer.Screen)
    fun wifiRules() = Dest(WIFI_RULES, Layer.Sheet)
    fun wifiAdd() = Dest(WIFI_ADD, Layer.Dialog)
    fun backup() = Dest(BACKUP, Layer.Sheet)

    // «О приложении» of «Настройки» (B6b-1): two sheets of the screen, and two screens over it
    fun whatsNew() = Dest(WHATS_NEW, Layer.Sheet)
    fun about() = Dest(ABOUT, Layer.Screen)
    fun licences() = Dest(LICENCES, Layer.Screen)
    /** One entry of «Лицензии» (card p3-third-party): the app's own licence or a third-party component, by its key. */
    fun licence(key: String) = Dest(LICENCE, Layer.Screen, key)
    fun monitor() = Dest(MONITOR, Layer.Sheet)
    fun messages() = Dest(MESSAGES, Layer.Sheet)

    fun shareSetup() = Dest(SHARE_SETUP, Layer.Screen)
    fun share() = Dest(SHARE, Layer.Sheet)
    /** [topic] of [com.csqtt.client.ui.share.ShareAsk]. */
    fun shareAsk(topic: String) = Dest(SHARE_ASK, Layer.Dialog, topic)

    fun proxyInfo() = Dest(PROXY_INFO, Layer.Sheet)
    fun proxyGuide() = Dest(PROXY_GUIDE, Layer.Sheet)
    fun proxyPassword() = Dest(PROXY_PASSWORD, Layer.Dialog)

    /** «Восстановить полную копию?» of the file [PendingRestore] keeps under [id] (U4). */
    fun restoreConfirm(id: String) = Dest(RESTORE_CONFIRM, Layer.Dialog, id)

    /** What stands for a subscription's URL where the URL itself must not be written. */
    fun subscriptionKey(url: String): String = url.trim().hashCode().toString()

    private val app: Map<String, @Composable (dest: Dest, close: () -> Unit) -> Unit> = mapOf(
        LINK_IMPORT to { dest, close -> LinkImportDialog(dest.arg, close) },
        PROFILES to { dest, close -> ProfilesSheet(close, look = dest.arg == LOOK) },
        ADD_PROFILE to { _, close -> AddProfileSheet(close) },
        PROFILE_RENAME to { dest, close -> ProfileRenameDialog(dest.arg.toIntOrNull(), close) },
        PROFILE_DELETE to { dest, close -> ProfileDeleteDialog(dest.arg.toIntOrNull(), close) },
        QR_SCANNER to { _, close -> QrScanner(close) },
        SUB_IMPORT to { _, close -> SubImportSheet(close) },
        SUB_EDIT to { dest, close -> SubEditSheet(dest.arg, close) },
        SUB_DELETE to { dest, close -> SubDeleteDialog(dest.arg, close) },
        SUB_CERT to { dest, close -> SubCertChangedDialog(dest.arg, close) },
        HASHES to { dest, close -> HashesSheet(dest.arg, close) },
        VK_ACCOUNTS to { dest, close -> VkAccountsSheet(dest.arg, close) },
        VK_TOKEN to { dest, close -> VkTokenSheet(dest.arg, close) },
        VK_SIGN_IN to { dest, close -> VkSignInDialog(dest.arg, close) },
        SERVER_VK_PASTE to { dest, close -> ServerVkPasteSheet(dest.arg, close) },
        SERVER_VK_MOVE to { dest, close -> ServerVkMoveSheet(dest.arg, close) },
        SERVER_VK_REMOVE to { dest, close -> ServerVkRemoveDialog(dest.arg, close) },
        DION_SIGN_IN to { dest, close -> DionSignInDialog(dest.arg, close) },
        DION_ACCOUNTS to { dest, close -> DionAccountsSheet(dest.arg, close) },
        SERVER_DION_PASTE to { dest, close -> ServerDionPasteSheet(dest.arg, close) },
        SERVER_DION_MOVE to { dest, close -> ServerDionMoveSheet(dest.arg, close) },
        SERVER_DION_REMOVE to { dest, close -> ServerDionRemoveDialog(dest.arg, close) },
        TURN_SUBNETS to { dest, close -> TurnSubnetsSheet(dest.arg, close) },
        RISK to { dest, close -> RiskDialog(dest.arg, close) },
        INFO to { dest, close -> InfoDialog(dest.arg, close) },
        VPS_LIST to { _, close -> VpsListSheet(close) },
        VPS_RENAME to { dest, close -> VpsRenameDialog(dest.arg, close) },
        SERVER_RENAME to { dest, close -> ServerRenameDialog(dest.arg, close) },
        SERVER_CERT to { dest, close -> ServerCertSheet(dest.arg, close) },
        VPS_DELETE to { dest, close -> VpsDeleteDialog(dest.arg, close) },
        SSH_KEYS to { dest, close -> SshKeysSheet(dest.arg, close) },
        HOST_KEY to { dest, close -> HostKeyDialog(dest.arg, close) },
        INSTANCE_DETAILS to { dest, close -> InstanceDetailsSheet(dest.arg, close) },
        PANEL_ACCESS to { dest, close -> PanelAccessSheet(dest.arg, close) },
        RUN_CONFIRM to { dest, close -> RunConfirm(dest.arg, close) },
        CREATE_SECRETS to { dest, close -> CreateSecretsSheet(dest.arg, close) },
        LOGIN_KEY to { dest, close -> LoginKeyDialog(dest.arg, close) },
        RUN_LOG to { dest, close -> RunLogSheet(dest.arg, close) },
        JOURNAL to { _, close -> JournalSheet(close) },
        ROUTES_APPS to { dest, close -> RoutesAppsSheet(dest.arg, close) },
        ROUTES_LIST to { dest, close -> RoutesListSheet(dest.arg, close) },
        RULES_TRANSFER to { dest, close -> RulesTransferSheet(dest.arg, close) },
        RU_LIST to { _, close -> RuListDialog(close) },
        SERVER_LIST to { dest, close -> ServerListSheet(dest.arg, close) },
        COPY_RULES to { dest, close -> CopyRulesSheet(dest.arg, close) },
        SETTINGS to { _, close -> SettingsScreen(close) },
        WIFI_RULES to { _, close -> WifiRulesSheet(close) },
        WIFI_ADD to { _, close -> WifiAddDialog(close) },
        BACKUP to { _, close -> BackupSheet(close) },
        RESTORE_CONFIRM to { dest, close -> RestoreConfirmDialog(dest.arg, close) },
        WHATS_NEW to { _, close -> WhatsNewSheet(close) },
        ABOUT to { _, close -> AboutScreen(close) },
        LICENCES to { _, close -> LicencesScreen(close) },
        LICENCE to { dest, close -> LicenceScreen(dest.arg, close) },
        MONITOR to { _, close -> MonitorSheet(close) },
        MESSAGES to { _, close -> com.csqtt.client.ui.home.MessagesSheet(close) },
        SHARE_SETUP to { _, close -> ShareSetupScreen(close) },
        SHARE to { _, close -> ShareSheet(close) },
        SHARE_ASK to { dest, close -> ShareAskDialog(dest.arg, close) },
        PROXY_INFO to { _, close -> ProxyInfoSheet(close) },
        PROXY_GUIDE to { _, close -> ProxyGuideSheet(close) },
        PROXY_PASSWORD to { _, close -> ProxyPasswordDialog(close) },
    )

    /** Set by instrumented tests only: routes of their own beside the app's. */
    @Volatile
    @VisibleForTesting
    var test: Map<String, @Composable (dest: Dest, close: () -> Unit) -> Unit> = emptyMap()

    fun find(route: String): (@Composable (dest: Dest, close: () -> Unit) -> Unit)? = test[route] ?: app[route]
}

/**
 * The csqtt:// link that waits for the user's answer. A link holds the connection password, so it is not in the saved
 * navigation (§4.2 rule 2): the route carries an id, and the link is kept here, in the app's private storage — where a
 * link lies once it is a profile — so the question is still there after a process death (rule 11). One link waits at a
 * time: a newer one takes its place, as its dialog does.
 */
internal object PendingLink {
    private const val PREFS = "pending_link"
    private const val ID = "id"
    private const val LINK = "link"

    @Volatile
    private var held: Pair<String, String>? = null

    /** Keeps [raw] and gives the id its dialog is opened with. */
    fun put(context: Context, raw: String): String {
        val id = UUID.randomUUID().toString()
        held = id to raw
        prefs(context).edit().putString(ID, id).putString(LINK, raw).apply()
        return id
    }

    /** The link [id] names, or null: answered, replaced by a newer one, or never kept. */
    fun get(context: Context, id: String): String? {
        held?.let { (heldId, raw) -> return raw.takeIf { heldId == id } }
        val stored = prefs(context)
        val raw = stored.getString(LINK, null)?.takeIf { stored.getString(ID, null) == id } ?: return null
        held = id to raw
        return raw
    }

    /** The question [id] is answered or dropped. A newer link that took its place stays. */
    fun clear(context: Context, id: String) {
        if (held?.first == id) held = null
        val stored = prefs(context)
        if (stored.getString(ID, null) == id) stored.edit().clear().apply()
    }

    /** No question stands (a fresh start of the app): whatever link was kept for one goes. */
    fun drop(context: Context) {
        held = null
        prefs(context).edit().clear().apply()
    }

    /** What a new process starts with: nothing in memory. For the test of the question outliving its process. */
    @VisibleForTesting
    fun forget() {
        held = null
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
