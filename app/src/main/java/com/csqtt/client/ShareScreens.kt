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
    data class On(val devices: Int) : ShareLook
    /** On without the helper: its devices are in the VPN, and nobody counts them. */
    data object Left : ShareLook
    /** A hotspot is on whose devices go past the VPN. */
    data object Outside : ShareLook
}

internal fun shareLook(state: ShareState, outside: Boolean): ShareLook = when (state) {
    is ShareState.On -> ShareLook.On(state.devices)
    ShareState.Starting, ShareState.ByHand, ShareState.Stopping -> ShareLook.Turning
    is ShareState.Lost -> if (state.past) ShareLook.Outside else ShareLook.Left
    is ShareState.Off -> if (outside) ShareLook.Outside else ShareLook.Off
}

/** What is said, once, of a change: a short message or a question. */
internal enum class ShareWord {
    Shared, ByHand, Idle, HotspotOff, NeedsWifi, SetUp, NotStarted, Stopped, NotAllowed,
    /** The hotspot may be on without csqtt's hand on it: its devices in the VPN, or past it. */
    Left, LeftPast,
}

/** One sharing after another, each change in its order: what to say of it, null for nothing. */
internal class ShareTeller {
    private var shared = false
    private var lost = false
    /** A lost hotspot was told of and is not known to be off since. */
    private var told = false

    fun next(state: ShareState, trial: Boolean): ShareWord? {
        val word = when (state) {
            is ShareState.On -> ShareWord.Shared.takeIf { !shared }
            ShareState.ByHand -> ShareWord.ByHand
            is ShareState.Lost -> when {
                // the set-up is in front and says what is missing
                trial && told -> null
                !trial && state.lacks != null -> ended(state.lacks, trial = false)
                state.past -> ShareWord.LeftPast
                else -> ShareWord.Left
            }
            ShareState.Starting, ShareState.Stopping -> null
            // the user has just switched the lost hotspot off: they know
            is ShareState.Off -> if (lost) null else ended(state.why, trial)
        }
        shared = when (state) {
            is ShareState.On -> true
            is ShareState.Off -> false
            else -> shared
        }
        lost = state is ShareState.Lost
        if (lost) told = true else if (state is ShareState.Off || state is ShareState.On) told = false
        return word
    }

    private fun ended(why: ShareEnd?, trial: Boolean): ShareWord? = when {
        // the set-up says the rest itself
        trial -> ShareWord.NotAllowed.takeIf { why == ShareEnd.NotOurs }
        else -> when (why) {
            null, ShareEnd.Worked -> null
            // it goes with the VPN, which says so itself; a VPN that never came up is another matter
            ShareEnd.VpnOff -> ShareWord.NotStarted.takeIf { !shared }
            ShareEnd.Idle -> ShareWord.Idle
            ShareEnd.HotspotOff -> ShareWord.HotspotOff
            ShareEnd.NeedsWifi -> ShareWord.NeedsWifi
            ShareEnd.NeedsDebugging, ShareEnd.NotSetUp -> ShareWord.SetUp
            else -> if (shared) ShareWord.Stopped else ShareWord.NotStarted
        }
    }
}

/** The set-up's check of the phone; [over]: ended, by [end], or null when the user broke it off. */
internal data class ShareTrial(val over: Boolean = false, val end: ShareEnd? = null)

/** What the phone tells of the set-up. */
internal data class ShareFacts(
    val developer: Boolean,
    val wifi: Boolean,
    /** «Отладка по Wi-Fi» is on, or the helper lives and needs it no more. */
    val wireless: Boolean,
    val paired: Boolean,
    val notifications: Boolean,
    /** Android 17: the devices of the local network may be looked at. */
    val nearby: Boolean,
)

internal enum class SetupMark { Done, Current, Waiting }

/** What stands under the steps. */
internal enum class SetupEnd { NoWifi, Checking, Again, Ready, ReadyByHand }

/** What the code cannot be typed or its window found without. */
internal enum class CodeNeeds { Notifications, Nearby }

internal data class ShareSetup(
    val developer: SetupMark,
    val wireless: SetupMark,
    val code: SetupMark,
    val end: SetupEnd? = null,
    val needs: CodeNeeds? = null,
    /** The phone was set up before and has switched its debugging off, as a restart does. */
    val again: Boolean = false,
)

internal fun shareSetup(facts: ShareFacts, trial: ShareTrial?): ShareSetup {
    fun done(end: SetupEnd) = ShareSetup(SetupMark.Done, SetupMark.Done, SetupMark.Done, end)
    // the check's own hotspot may take the phone's Wi-Fi, and its debugging with it: what the check says goes first
    if (trial?.over == false) return done(SetupEnd.Checking)
    if (trial?.end == ShareEnd.Worked) return done(SetupEnd.Ready)
    if (trial?.end == ShareEnd.Refused) return done(SetupEnd.ReadyByHand)
    val code = if (facts.paired && facts.nearby) SetupMark.Done else SetupMark.Waiting
    return when {
        !facts.developer -> ShareSetup(SetupMark.Current, SetupMark.Waiting, code, again = facts.paired)
        !facts.wireless -> ShareSetup(SetupMark.Done, SetupMark.Current, code, SetupEnd.NoWifi.takeIf { !facts.wifi }, again = facts.paired)
        // a phone that was set up can lack the permission alone: updated to Android 17, or the user took it back
        !facts.paired || !facts.nearby -> ShareSetup(
            SetupMark.Done, SetupMark.Done, SetupMark.Current,
            needs = if (!facts.paired && !facts.notifications) CodeNeeds.Notifications else if (!facts.nearby) CodeNeeds.Nearby else null,
        )
        trial == null -> done(SetupEnd.Checking)
        else -> done(SetupEnd.Again)
    }
}

/**
 * A check that ended before any hotspot, for want of a step the phone has since undone, is no answer once the step is done
 * again: a new one is made. One that came as far as the hotspot is repeated by the user alone, as the hotspot itself can take
 * the phone's Wi-Fi and its debugging with it, and a check would follow a check for ever.
 */
internal fun trialIsStale(setup: ShareSetup, trial: ShareTrial?): Boolean =
    trial?.end in setOf(ShareEnd.NeedsWifi, ShareEnd.NeedsDebugging, ShareEnd.NotSetUp) &&
        SetupMark.Current in listOf(setup.developer, setup.wireless, setup.code)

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
