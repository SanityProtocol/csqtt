package com.csqtt.client

/*
 * What the screens of «Раздать VPN» show and say (card p3-share-screens; the design: docs/CSQTT-261-SHARE-SCREENS-DESIGN.md
 * of the workshop), without Android and Compose in it.
 */

/** The icon on «Главная». */
internal sealed interface ShareLook {
    data object Off : ShareLook
    /** On its way on or off. */
    data object Turning : ShareLook
    /** [devices]: null while nobody counts them. */
    data class On(val devices: Int?) : ShareLook
    /** A hotspot is on whose devices go past the VPN. */
    data object Outside : ShareLook
    /** The same of a computer at the cable. */
    data object CableOutside : ShareLook
}

internal fun shareLook(state: ShareState, outside: Boolean, cable: Boolean = false): ShareLook = when (state) {
    is ShareState.On -> ShareLook.On(state.devices)
    ShareState.Starting, is ShareState.ByHand, ShareState.Stopping -> ShareLook.Turning
    is ShareState.Lost -> ShareLook.Outside
    is ShareState.Off -> if (outside) ShareLook.Outside else if (cable) ShareLook.CableOutside else ShareLook.Off
}

/** The row of a computer at the cable. */
internal enum class CableLook {
    /** «USB-модем» is off. */
    Off,
    /** It is on and the VPN is not: the phone's own internet, as the phone itself has. */
    Plain,
    Vpn, Past,
    /** It is being taken into the VPN. */
    Coming,
}

/** [ready]: the VPN is connected; [hears]: the phone says where a computer goes, without that it is never taken in. */
internal fun cableLook(cable: Boolean, stands: Boolean, way: ShareWay, vpn: Boolean, ready: Boolean, stuck: Boolean, hears: Boolean): CableLook = when {
    !cable -> CableLook.Off
    !vpn -> CableLook.Plain
    way == ShareWay.Ours && stands && ready -> CableLook.Vpn
    way == ShareWay.Other && stuck || !stands && !hears -> CableLook.Past
    else -> CableLook.Coming
}

/**
 * How long a computer at the cable has to be past the VPN before that is said, and no longer so before it is taken back. At once where
 * the phone says how it ended; while it changes its network the computer goes nowhere for a moment, and that is no end of it.
 */
internal fun cableWordAfter(past: Boolean, look: CableLook): Long = when {
    past -> 1_000L
    look == CableLook.Coming || look == CableLook.Past -> 3_000L
    else -> 0L
}

/** What is said, once, of a change: a short message or a question. */
internal enum class ShareWord {
    Shared, ByHand, ByHandAlone, Idle, HotspotOff, NeedsWifi, SetUp, NotStarted, Stopped, NotAllowed,
    /** The hotspot is on without csqtt's hand on it: its devices have no internet, or go past the VPN. */
    Left, LeftPast,
    /** A computer at the cable that went past the VPN goes through it now. */
    CableTaken,
    /** It was left without internet. */
    CableLost,
}

/** One sharing after another, each change in its order: what to say of it, null for nothing. */
internal class ShareTeller {
    private var shared = false
    private var lost = false
    /** A lost hotspot was told of and is not known to be off since. */
    private var told = false
    /** Checks one after another whose hotspot went past the VPN: it may be chance once. */
    private var strayed = 0

    fun next(state: ShareState, trial: Boolean): ShareWord? {
        val word = when (state) {
            is ShareState.On -> ShareWord.Shared.takeIf { !shared }
            is ShareState.ByHand -> if (state.alone) ShareWord.ByHandAlone else ShareWord.ByHand
            is ShareState.Lost -> when {
                // the set-up is in front and says what is missing
                trial && told -> null
                !trial && state.lacks != null -> ended(state.lacks, trial = false)
                else -> ShareWord.LeftPast
            }
            ShareState.Starting, ShareState.Stopping -> null
            // the user has just switched the hotspot that was left on off: they know
            is ShareState.Off -> if (state.left) ShareWord.Left else if (lost) null else ended(state.why, trial)
        }
        shared = when (state) {
            is ShareState.On -> true
            is ShareState.Off -> false
            else -> shared
        }
        lost = state is ShareState.Lost || (state as? ShareState.Off)?.left == true
        if (state is ShareState.Lost) told = true else if (state is ShareState.Off || state is ShareState.On) told = false
        return word
    }

    /** The set-up says the rest itself. */
    private fun checked(why: ShareEnd?): ShareWord? {
        if (why == ShareEnd.NotOurs) strayed++ else if (why == ShareEnd.Worked) strayed = 0
        if (strayed < CHECKS_TO_REFUSE) return null
        strayed = 0
        return ShareWord.NotAllowed
    }

    private fun ended(why: ShareEnd?, trial: Boolean): ShareWord? = when {
        trial -> checked(why)
        else -> when (why) {
            null, ShareEnd.Worked -> null
            // it goes with the VPN, which says so itself; a VPN that never came up is another matter
            ShareEnd.VpnOff -> ShareWord.NotStarted.takeIf { !shared }
            ShareEnd.Idle -> ShareWord.Idle
            ShareEnd.HotspotOff -> ShareWord.HotspotOff
            ShareEnd.NeedsWifi -> ShareWord.NeedsWifi
            in DEBUGGING_ENDS, ShareEnd.NotSetUp -> ShareWord.SetUp
            else -> if (shared) ShareWord.Stopped else ShareWord.NotStarted
        }
    }

    private companion object {
        const val CHECKS_TO_REFUSE = 2
    }
}

/** The set-up's check of the phone; [over]: ended, by [end], or null when the user broke it off. */
internal data class ShareTrial(val over: Boolean = false, val end: ShareEnd? = null)

/** What the phone tells an app of one of its debugging's switches. */
internal enum class Told(val word: String) { On("включена"), Off("выключена"), Unknown("— не видно") }

/**
 * Android 17 answers every app «0» for the developer options and USB debugging, its second quarterly release for Wireless
 * debugging too, whatever they are. Nor is a «1» taken there: it gets through by chance, and Wireless debugging's stands
 * while the phone still asks the user about the network.
 */
internal fun told(on: Boolean, sdk: Int): Told = if (sdk >= HIDDEN_SDK) Told.Unknown else if (on) Told.On else Told.Off

private const val HIDDEN_SDK = 37

/** What the phone tells of the set-up. */
internal data class ShareFacts(
    val developer: Told,
    val wifi: Boolean,
    /** «Отладка по Wi-Fi» is on, or the helper lives and needs it no more. */
    val wireless: Told,
    val paired: Boolean,
    val notifications: Boolean,
    /** Android 17: the devices of the local network may be looked at. */
    val nearby: Boolean,
    /** It was paired until the phone forgot csqtt, just now. */
    val forgot: Boolean = false,
    /** csqtt may switch the debugging on: the phone gave it the right. */
    val itself: Boolean = false,
    /** The phone's maker keeps that right from csqtt until the user allows it ([keepsRight]). */
    val keeps: Boolean = false,
)

/** Phones whose system refuses the shell's grants while their own developer switch stands as it came. */
internal fun keepsRight(maker: String) = maker.lowercase() in setOf("oneplus", "oppo", "realme")

internal enum class SetupMark { Done, Current, Waiting }

/** What stands under the steps. */
internal enum class SetupEnd { NoWifi, Checking, Again, Ready, ReadyByHand }

/** Why a check came to nothing, as far as the user can do something of their own about it. */
internal enum class CheckMiss { Debugging, PastVpn, Other }

/** What the code cannot be typed or its window found without. */
internal enum class CodeNeeds { Notifications, Nearby }

internal data class ShareSetup(
    val developer: SetupMark,
    val wireless: SetupMark,
    val code: SetupMark,
    val end: SetupEnd? = null,
    val needs: CodeNeeds? = null,
    /** The phone was set up before and its debugging is off: a restart does that, another network, the user. */
    val again: Boolean = false,
    /** It was set up before and has forgotten csqtt: the code is needed once more. */
    val forgot: Boolean = false,
    /** With [SetupEnd.Again]. */
    val miss: CheckMiss = CheckMiss.Other,
    /** The debugging is asked for again and again on this phone, and the user can end that. */
    val hint: Boolean = false,
    /** The phone does not say whether the first step is done: the user does, and can take it back from the second. */
    val unseen: Boolean = false,
)

/** [passed]: the user's own word of the first step, where the phone does not say: done, or to be done after all. */
internal fun shareSetup(facts: ShareFacts, trial: ShareTrial?, passed: Boolean? = null): ShareSetup {
    fun done(end: SetupEnd) = ShareSetup(SetupMark.Done, SetupMark.Done, SetupMark.Done, end)
    // the check's own hotspot may take the phone's Wi-Fi, and its debugging with it: what the check says goes first
    if (trial?.over == false) return done(SetupEnd.Checking)
    if (trial?.end == ShareEnd.Worked) return done(SetupEnd.Ready)
    if (trial?.end == ShareEnd.Refused) return done(SetupEnd.ReadyByHand)
    val code = if (facts.paired && facts.nearby) SetupMark.Done else SetupMark.Waiting
    // the check switches it on, and the user is asked where that came to nothing
    val wireless = facts.wireless == Told.On || facts.itself && facts.paired && facts.wifi && trial?.end !in DEBUGGING_ENDS
    // a pairing, also one the phone forgot since, was made with the developer options on
    val developer = facts.developer == Told.On ||
        facts.developer == Told.Unknown && (facts.wireless == Told.On || passed ?: (facts.paired || facts.forgot))
    return when {
        !developer -> ShareSetup(SetupMark.Current, SetupMark.Waiting, code, again = facts.paired, unseen = facts.developer == Told.Unknown)
        // its port is what tells that it is on, and is not found without the permission
        !wireless && facts.wireless == Told.Unknown && !facts.nearby -> ShareSetup(
            SetupMark.Done, SetupMark.Current, code, needs = CodeNeeds.Nearby, again = facts.paired,
        )
        !wireless -> ShareSetup(
            SetupMark.Done, SetupMark.Current, code, SetupEnd.NoWifi.takeIf { !facts.wifi },
            again = facts.paired, hint = facts.paired && facts.keeps && !facts.itself, unseen = facts.developer == Told.Unknown,
        )
        // a phone that was set up can lack the permission alone: updated to Android 17, or the user took it back
        !facts.paired || !facts.nearby -> ShareSetup(
            SetupMark.Done, SetupMark.Done, SetupMark.Current,
            needs = if (!facts.paired && !facts.notifications) CodeNeeds.Notifications else if (!facts.nearby) CodeNeeds.Nearby else null,
            forgot = !facts.paired && facts.forgot,
        )
        trial == null -> done(SetupEnd.Checking)
        else -> done(SetupEnd.Again).copy(
            miss = when (trial.end) {
                ShareEnd.NoPort, ShareEnd.NoAnswer -> CheckMiss.Debugging
                ShareEnd.NotOurs, ShareEnd.NotOursBeside -> CheckMiss.PastVpn
                else -> CheckMiss.Other
            },
        )
    }
}

/**
 * A check that ended before any hotspot, for want of a step the phone has since undone, is no answer once the step is done
 * again: a new one is made. One that came as far as the hotspot is repeated by the user alone, as the hotspot itself can take
 * the phone's Wi-Fi and its debugging with it, and a check would follow a check for ever.
 */
internal fun trialIsStale(facts: ShareFacts, trial: ShareTrial?, passed: Boolean? = null): Boolean {
    val setup = shareSetup(facts, trial, passed)
    return when {
        // the debugging came on after all: the user's «yes» was late. Dropped sooner it would be tried again and again by itself
        facts.itself && trial?.end in DEBUGGING_ENDS ->
            (trial?.end == ShareEnd.NeedsDebugging || trial?.end == ShareEnd.DebuggingUnseen) && facts.wireless == Told.On
        else -> trial?.end in DEBUGGING_ENDS + ShareEnd.NeedsWifi + ShareEnd.NotSetUp &&
            SetupMark.Current in listOf(setup.developer, setup.wireless, setup.code)
    }
}

/** The phone as csqtt hears of the helper's end, at once unless Android holds csqtt still: any of these can be why. */
internal data class HelperEnd(val cable: Boolean, val usbDebugging: Told, val developer: Told, val screen: Boolean) {
    fun words() = "кабель ${if (cable) "подключён" else "не подключён"}, отладка по USB ${usbDebugging.word}, " +
        "режим разработчика ${when (developer) { Told.On -> "включён"; Told.Off -> "выключен"; Told.Unknown -> developer.word }}, экран ${if (screen) "включён" else "выключен"}"
}

/** The hotspot's name and password; an open one has an empty password. */
internal data class ShareNet(val name: String, val password: String) {
    override fun toString() = "ShareNet"
}

/** What was typed on this phone, once the store has answered; none: null. */
internal class TypedNet(val net: ShareNet?)

/** What the phone itself gave; null: nothing, or Android's word for a name it cannot spell. */
internal fun phoneNet(state: ShareState.On): ShareNet? =
    state.name?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }?.let { ShareNet(it, state.password.orEmpty()) }

/** WPA2 and WPA3 take 8 to 63 characters; none is an open hotspot. */
internal fun sharePasswordFits(password: String) = password.isEmpty() || password.length in 8..63

/** The text of the QR code every phone's camera joins a Wi-Fi network by. */
internal fun wifiQrText(net: ShareNet): String {
    fun plain(text: String) = text.replace(Regex("""([\\;,:"])"""), "\\\\$1")
    return if (net.password.isEmpty()) "WIFI:T:nopass;S:${plain(net.name)};;" else "WIFI:T:WPA;S:${plain(net.name)};P:${plain(net.password)};;"
}
