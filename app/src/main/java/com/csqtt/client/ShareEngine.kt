package com.csqtt.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/*
 * The rules of «Раздать VPN» (plan CSQTT-VPN-SHARING §2.4 and §9, card p3-share-helper), without Android in them: what a
 * sharing goes through, what ends it and in which order it is taken down. The phone is [ShareWorld], the helper
 * [ShareHands]; the tests put fakes there.
 */

/** Why a sharing ended, or did not begin; [log]: as «Логи» says it. */
internal enum class ShareEnd(val log: String) {
    VpnOff("VPN выключен"),
    Idle("5 минут никто не подключён"),
    HotspotOff("точка доступа выключена на телефоне"),
    NotOurs("телефон повёл точку доступа мимо VPN"),
    NetworkLost("сеть раздачи пропала"),
    /** Our network stood, and the phone did not say in time where the hotspot goes out. */
    NoWay("телефон не сказал, куда ведёт точка доступа"),
    NoNetwork("телефон не дал сеть раздачи"),
    NoCore("ядро не приняло сеть раздачи"),
    Refused("телефон не дал включить точку доступа"),
    NotSetUp("настройка не пройдена"),
    NeedsWifi("для запуска нужна сеть Wi-Fi"),
    NeedsDebugging("отладка по Wi-Fi выключена"),
    /** It is on, and its port is not found. */
    NoPort("порт отладки по Wi-Fi не найден"),
    NoAnswer("отладка по Wi-Fi не отвечает"),
    HelperFailed("помощник не запустился"),
    HelperGone("помощник остановлен телефоном"),
    /** The hotspot did not go off on our word. */
    StillOn("точка доступа не выключается"),
    /** The trial of the set-up came through. */
    Worked("телефон подходит"),
}

/** What card 4 shows of a sharing. */
internal sealed interface ShareState {
    /** Not sharing; [why]: how the last one ended, null for the user's own word or none yet. */
    data class Off(val why: ShareEnd? = null) : ShareState
    data object Starting : ShareState
    /** The phone refused our start: the user switches the hotspot on, and it is taken in. */
    data object ByHand : ShareState
    /** [name] and [password]: the hotspot's; null where the phone does not give them. */
    data class On(val devices: Int, val name: String?, val password: String?) : ShareState
    data object Stopping : ShareState
    /**
     * The hotspot we started may be on and csqtt cannot switch it off: the user is asked to. Its guests stay in our network
     * while csqtt lives; [past]: csqtt and the helper were both gone, and the guests go past the VPN. [lacks]: what kept a new
     * helper from starting when sharing was asked for again.
     */
    data class Lost(val past: Boolean, val lacks: ShareEnd? = null) : ShareState
}

/** Where the hotspot goes out: nowhere yet, through our network, or past the VPN. */
internal enum class ShareWay { None, Ours, Other }

internal data class HotspotView(val on: Boolean = false, val devices: Int = 0, val way: ShareWay = ShareWay.None)

/** A living helper. */
internal interface ShareHands {
    /** False once Android says the process is gone; a late answer says nothing. */
    val alive: StateFlow<Boolean>
    val hotspot: StateFlow<HotspotView>
    /** 0: the hotspot is started; else why not. */
    suspend fun start(band24: Boolean): Int
    suspend fun stop()
    /** The access point is all the way off, or failed; else Android refuses a start. Null: this phone does not say. */
    suspend fun idle(): Boolean?
    /** The hotspot's name and password. */
    suspend fun name(): Pair<String, String>?
}

internal interface ShareWorld {
    /** A run is on and not paused; connected or not. */
    val vpn: StateFlow<Boolean>
    val helper: StateFlow<ShareHands?>
    /** The network the hotspot goes out through stands. */
    val network: StateFlow<Boolean>
    /** Whether a hotspot is on by the phone's own word, past the helper; null: it has not said. */
    val hotspotOn: StateFlow<Boolean?>
    /** «Останавливать, если никто не подключён» */
    val stopWhenIdle: Flow<Boolean>
    /** Starts the helper; null: it lives. */
    suspend fun bringHelper(): ShareEnd?
    suspend fun openNetwork(): Boolean
    /** The network's packets go to the core from now on, after a restart of it too. */
    suspend fun giveCore(): Boolean
    suspend fun closeNetwork()
    /** Kept past csqtt's own death: a hotspot of ours may be on. */
    suspend fun keepMayBeOn(may: Boolean)
    /** As csqtt starts: a hotspot of ours was left on, by [keepMayBeOn]'s word and the phone's. */
    suspend fun leftOn(): Boolean
    /** Returns [ms] later, behind a dark screen too. */
    suspend fun sleepThrough(ms: Long)
    fun changed(state: ShareState)
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ShareEngine(private val world: ShareWorld) {
    private enum class Wish { Off, Share, Trial }

    private val wish = MutableStateFlow(Wish.Off)
    private val mutableState = MutableStateFlow<ShareState>(ShareState.Off())
    val state: StateFlow<ShareState> = mutableState

    /** The hotspot may be on by our doing: set before a start is sent, cleared by the helper's word that it is off. */
    private var mayBeOn = false

    /** It was left on by a csqtt that died with the helper. */
    private var past = false

    fun on() { wish.value = Wish.Share }
    fun off() { wish.value = Wish.Off }
    /** False: there is a wish already, and it stands. */
    fun trial(): Boolean = wish.compareAndSet(Wish.Off, Wish.Trial)

    /** Sharing is asked for, whatever it has come to: the Wi-Fi pause leaves the VPN on meanwhile. */
    val wanted: Flow<Boolean> = wish.combine(mutableState) { wish, _ -> wish == Wish.Share }.distinctUntilChanged()
    val isWanted: Boolean get() = wish.value == Wish.Share

    /**
     * One sharing after another, for the process' life. The taps change the wish alone, and the last one stands: a
     * sharing goes on until it ends by itself or is no longer wished, is taken down whole, and only then the next begins.
     */
    suspend fun run() {
        if (world.leftOn()) {
            mayBeOn = true
            past = true
            show(ShareState.Lost(past = true))
        }
        while (true) {
            val wished = nextWish() ?: continue
            show(ShareState.Starting)
            val why = firstOf({ share(trial = wished == Wish.Trial) }, { wish.first { it == Wish.Off }; null })
            // from here on a tap asks for a new sharing; one made during the trial is still to be done
            wish.compareAndSet(wished, Wish.Off)
            withContext(NonCancellable) { takeDown(why) }
        }
    }

    /** Null: nothing new is wished, but a hotspot csqtt had lost hold of is off by the phone's own word. */
    private suspend fun nextWish(): Wish? {
        if (mutableState.value !is ShareState.Lost) return wish.first { it != Wish.Off }
        val wished = firstOf({ wish.first { it != Wish.Off } }, { offForGood(world.hotspotOn); null })
        if (wished == null) {
            isOff()
            world.closeNetwork()
            show(ShareState.Off(ShareEnd.HelperGone))
        }
        return wished
    }

    /**
     * Android says «off» for a moment as a hotspot's interface appears, and the phone's settings switch a hotspot off and on
     * again when its name, password or band is saved: an «off» counts once it has lasted.
     */
    private suspend fun offForGood(on: Flow<Boolean?>) {
        on.distinctUntilChanged().transformLatest {
            if (it == false) {
                delay(OFF_LASTS_MS)
                emit(Unit)
            }
        }.first()
    }

    private suspend fun isOff() {
        mayBeOn = false
        past = false
        world.keepMayBeOn(false)
    }

    private fun show(state: ShareState) {
        if (mutableState.value == state) return
        mutableState.value = state
        world.changed(state)
    }

    /** The first of [ways] to return; the others are cancelled. */
    private suspend fun <T> firstOf(vararg ways: suspend () -> T): T = coroutineScope {
        val runs = ways.map { way -> async { way() } }
        val first = select { runs.forEach { run -> run.onAwait { it } } }
        runs.forEach { it.cancel() }
        first
    }

    private suspend fun share(trial: Boolean): ShareEnd {
        if (trial) return withHelper(trial = true)
        // a tap may have started the VPN too
        withTimeoutOrNull(VPN_WAIT_MS) { world.vpn.first { it } } ?: return ShareEnd.VpnOff
        return firstOf({ world.vpn.first { !it }; ShareEnd.VpnOff }, { withHelper(trial = false) })
    }

    private suspend fun withHelper(trial: Boolean): ShareEnd {
        world.bringHelper()?.let { return it }
        // one that is dead already is sent no start: nothing of it can be on
        val hands = world.helper.value?.takeIf { it.alive.value } ?: return ShareEnd.HelperGone
        return firstOf({ hands.alive.first { !it }; ShareEnd.HelperGone }, { through(hands, trial) })
    }

    private suspend fun through(hands: ShareHands, trial: Boolean): ShareEnd {
        // a hotspot keeps the way out it began with: one that is on is switched off first
        if ((hands.hotspot.value.on || hands.idle() == false) && !switchOff(hands)) return ShareEnd.StillOn
        world.closeNetwork()
        if (!world.openNetwork()) return ShareEnd.NoNetwork
        // before the hotspot: the first packet of a guest finds the core
        if (!trial && !world.giveCore()) return ShareEnd.NoCore
        switchOn(hands, trial)?.let { return it }
        if (trial) return ShareEnd.Worked
        return firstOf(
            { offForGood(hands.hotspot.map { it.on }); ShareEnd.HotspotOff },
            { hands.hotspot.first { it.on && it.way == ShareWay.Other }; ShareEnd.NotOurs },
            { world.network.first { !it }; ShareEnd.NetworkLost },
            { idle(hands); ShareEnd.Idle },
            { showOn(hands) },
        )
    }

    private suspend fun showOn(hands: ShareHands): Nothing {
        var on = false
        var named: Pair<String, String>? = null
        hands.hotspot.collect {
            // one that came back may have another name
            if (it.on && !on) named = hands.name()
            on = it.on
            show(ShareState.On(it.devices, named?.first, named?.second))
        }
    }

    /** Null: the hotspot is on and goes out through our network. */
    private suspend fun switchOn(hands: ShareHands, trial: Boolean): ShareEnd? {
        var last: ShareWay? = null
        repeat(WAY_TRIES) { attempt ->
            // the way was chosen by the order the phone keeps its networks in: the same network would meet the same one
            if (attempt > 0) {
                world.closeNetwork()
                if (!world.openNetwork()) return ShareEnd.NoNetwork
                if (!trial && !world.giveCore()) return ShareEnd.NoCore
            }
            mayBeOn = true
            world.keepMayBeOn(true)
            // a phone that refuses on 5 GHz may start on 2.4
            val way = start(hands, band24 = false) ?: start(hands, band24 = true) ?: return if (trial) ShareEnd.Refused else byHand(hands)
            if (way == ShareWay.Ours) return null
            if (!switchOff(hands)) return ShareEnd.StillOn
            last = way
        }
        return missed(last)
    }

    /** The end of a hotspot that is on and not in our network: past the VPN is said only of one seen there while the network stood. */
    private fun missed(way: ShareWay?): ShareEnd = when {
        !world.network.value -> ShareEnd.NetworkLost
        way == ShareWay.Other -> ShareEnd.NotOurs
        else -> ShareEnd.NoWay
    }

    /** The hotspot's way out, None if the phone did not say in time or our network is gone; null: the phone did not start it. */
    private suspend fun start(hands: ShareHands, band24: Boolean): ShareWay? = if (hands.start(band24) == 0) wayOut(hands) else null

    private suspend fun byHand(hands: ShareHands): ShareEnd? {
        show(ShareState.ByHand)
        val on = firstOf({ hands.hotspot.first { it.on }; true }, { world.sleepThrough(IDLE_MS); false })
        if (!on) return ShareEnd.Refused
        show(ShareState.Starting)
        val way = wayOut(hands)
        return if (way == ShareWay.Ours) null else missed(way)
    }

    private suspend fun wayOut(hands: ShareHands): ShareWay? = firstOf(
        {
            val view = withTimeoutOrNull(WAY_WAIT_MS) { hands.hotspot.first { it.on && it.way != ShareWay.None } }
            if (view == null || !world.network.value) ShareWay.None else view.way
        },
        {
            // before Android 16 a start is answered before the access point is on, and that it failed is not said: it is at
            // rest again. A maker's Android may take its time to leave the rest at all
            withTimeoutOrNull(START_LATEST_MS) { while (hands.idle() == true) delay(LOOK_MS) }
            while (hands.idle() != true) delay(LOOK_MS)
            null
        },
    )

    /** Returns once nobody has been connected for [IDLE_MS], while the user wants that to end a sharing. */
    private suspend fun idle(hands: ShareHands) {
        hands.hotspot.combine(world.stopWhenIdle) { view, stops -> stops && view.devices == 0 }
            .distinctUntilChanged()
            .transformLatest { idle ->
                if (idle) {
                    world.sleepThrough(IDLE_MS)
                    emit(Unit)
                }
            }
            .first()
    }

    /** True once the hotspot is off by the helper's word, and the access point is all the way down. */
    private suspend fun switchOff(hands: ShareHands): Boolean {
        repeat(OFF_TRIES) {
            hands.stop()
            val off = firstOf(
                { withTimeoutOrNull(OFF_WAIT_MS) { do delay(LOOK_MS) while (hands.hotspot.value.on || hands.idle() == false) } != null },
                { hands.alive.first { !it }; false },
            )
            if (off) {
                isOff()
                return true
            }
            if (!hands.alive.value) return false
        }
        return false
    }

    /**
     * The hotspot first, then its network: until the hotspot is off the network stays, and a guest's packets end in it
     * instead of going past the VPN. Where csqtt cannot switch the hotspot off, the network is left standing.
     */
    private suspend fun takeDown(why: ShareEnd?) {
        val hands = world.helper.value
        if (mayBeOn) {
            show(ShareState.Stopping)
            if (hands == null || !hands.alive.value || !switchOff(hands)) {
                show(ShareState.Lost(past, why.takeIf { it == ShareEnd.NeedsWifi || it == ShareEnd.NotSetUp || it in DEBUGGING_ENDS }))
                return
            }
        }
        world.closeNetwork()
        show(ShareState.Off(why))
    }

    companion object {
        const val IDLE_MS = 5 * 60_000L
        private const val VPN_WAIT_MS = 30_000L
        private const val WAY_WAIT_MS = 10_000L
        private const val WAY_TRIES = 2
        private const val OFF_WAIT_MS = 10_000L
        private const val OFF_TRIES = 2
        private const val OFF_LASTS_MS = 10_000L
        private const val START_LATEST_MS = 5_000L
        private const val LOOK_MS = 250L
    }
}

/** What the phone's debugging stood in the way with: the set-up says what to do. */
internal val DEBUGGING_ENDS = setOf(ShareEnd.NeedsDebugging, ShareEnd.NoPort, ShareEnd.NoAnswer)

/**
 * Android's hotspot is told of the phone's networks one by one as it starts, takes the default one if that comes before
 * ours, and since Android 14 does not look again: its guests would go past the VPN. The order is the phone's, by chance and
 * fixed for as long as a network stands, so before any hotspot is on ours is made anew until it stands [first], for
 * [FIRST_MS] at most. Null: no network came; else whether ours stands first.
 */
internal suspend fun openStandingFirst(now: () -> Long, open: suspend () -> Boolean, first: suspend () -> Boolean, close: suspend () -> Unit): Boolean? {
    val until = now() + FIRST_MS
    while (true) {
        if (!open()) return null
        if (first()) return true
        if (now() >= until) return false
        close()
    }
}

private const val FIRST_MS = 3_000L
