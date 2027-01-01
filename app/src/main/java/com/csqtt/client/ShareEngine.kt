package com.csqtt.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.EmptyCoroutineContext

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
    /** The same beside a computer at the cable or a device on Bluetooth: Android has one way out for all it shares, and that says nothing of the phone. */
    NotOursBeside("телефон повёл точку доступа мимо VPN вслед за тем, что он уже раздаёт по кабелю или Bluetooth"),
    NetworkLost("сеть раздачи пропала"),
    /** Our network stood, and the phone did not say in time where the hotspot goes out. */
    NoWay("телефон не сказал, куда ведёт точка доступа"),
    NoNetwork("телефон не дал сеть раздачи"),
    NoCore("ядро не приняло сеть раздачи"),
    Refused("телефон не дал включить точку доступа"),
    NotSetUp("настройка не пройдена"),
    NeedsWifi("для запуска нужна сеть Wi-Fi"),
    NeedsDebugging("отладка по Wi-Fi выключена"),
    /** No port of it is found on a phone that does not say whether it is on ([Told.Unknown]): most likely it is off. */
    DebuggingUnseen("не видно, включена ли отладка по Wi-Fi"),
    /** It is on, and its port is not found. */
    NoPort("порт отладки по Wi-Fi не найден"),
    NoAnswer("отладка по Wi-Fi не отвечает"),
    HelperFailed("помощник не запустился"),
    HelperGone("помощник остановлен телефоном"),
    /** The hotspot did not go off on our word. */
    StillOn("точка доступа не выключается"),
    /** Without the helper the user is asked to switch it on. */
    NotSwitchedOn("точку доступа не включили"),
    /** The trial of the set-up came through. */
    Worked("телефон подходит"),
}

/** What card 4 shows of a sharing. */
internal sealed interface ShareState {
    /**
     * Not sharing; [why]: how the last one ended, null for the user's own word or none yet. [left]: the hotspot may be on yet
     * and csqtt cannot switch it off. Its guests are in our network and go nowhere from there; the user is asked to.
     */
    data class Off(val why: ShareEnd? = null, val left: Boolean = false) : ShareState
    data object Starting : ShareState
    /**
     * The user switches the hotspot on, and it is taken in: the phone refused our start, or, [alone], no helper is there for
     * one. [strayed]: it is on and goes past the VPN, so it has to go off and on again.
     */
    data class ByHand(val alone: Boolean = false, val strayed: Boolean = false) : ShareState
    /** [devices]: null without the helper, nobody else counts them. [name] and [password]: null where the phone does not give them. */
    data class On(val devices: Int?, val name: String?, val password: String?) : ShareState
    data object Stopping : ShareState
    /**
     * csqtt and the helper were both gone while the hotspot was on: its guests go past the VPN, and the user is asked to switch
     * it off. [lacks]: what kept a new helper from starting when sharing was asked for again.
     */
    data class Lost(val lacks: ShareEnd? = null) : ShareState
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
    /**
     * Takes the computer at the cable's [name] out of what the phone shares, or back in; its USB mode stays as it is. False: the
     * phone did not, as none does from Android 16 on.
     */
    suspend fun cable(name: String, shared: Boolean): Boolean
    /** «USB-модем» off and on again, for a phone that refuses [cable]. False: not by this helper, which would end with it, or the phone refused. */
    suspend fun cableAgain(): Boolean
}

internal interface ShareWorld {
    /** A run is on and not paused; connected or not. */
    val vpn: StateFlow<Boolean>
    /** A run is asked for, on or paused, and the feature is on: our network stands ready meanwhile. */
    val runAsked: StateFlow<Boolean>
    val helper: StateFlow<ShareHands?>
    /** The network the hotspot goes out through stands. */
    val network: StateFlow<Boolean>
    /** Whether a hotspot is on by the phone's own word, past the helper; null: it has not said. */
    val hotspotOn: StateFlow<Boolean?>
    /** Where Android itself says a hotspot goes out, past the helper; None: nowhere, or this phone does not say. */
    val way: StateFlow<ShareWay>
    /** The phone shares its internet by cable or Bluetooth. */
    val others: StateFlow<Boolean>
    /** The cable's interface while the phone shares its internet on it. */
    val cable: StateFlow<String?>
    /** The phone's networks with internet, VPNs and ours aside: as they change another one may stand before ours. */
    val phoneNetworks: StateFlow<Set<Any>>
    /** «Останавливать, если никто не подключён» */
    val stopWhenIdle: Flow<Boolean>
    /** Starts the helper; null: it lives. */
    suspend fun bringHelper(): ShareEnd?
    /** [patient]: nobody waits for it, and it is made anew for longer until it stands first ([openStandingFirst]). */
    suspend fun openNetwork(patient: Boolean = false): Boolean
    /** Whether a hotspot that comes on is told of our network before the phone's own ([openStandingFirst]). */
    suspend fun standsFirst(): Boolean
    /** The network's packets go to the core from now on, after a restart of it too. Waits for a core that is starting. */
    suspend fun giveCore(): Boolean
    /** They go nowhere from now on, and the network stands. */
    suspend fun dropCore()
    suspend fun closeNetwork()
    /** Kept past csqtt's own death: a hotspot of ours may be on. */
    suspend fun keepMayBeOn(may: Boolean)
    /** As csqtt starts: a hotspot of ours was left on, by [keepMayBeOn]'s word and the phone's. */
    suspend fun leftOn(): Boolean
    /** Returns [ms] later, behind a dark screen too. */
    suspend fun sleepThrough(ms: Long)
    fun changed(state: ShareState)
    /** A computer that went past the VPN goes through it now. */
    fun cableTaken()
    /** It was taken out, and the phone did not take it back: it has no internet. */
    fun cableLost()
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ShareEngine(private val world: ShareWorld) {
    /** [TakeIn]: a hotspot the user switched on in the phone's settings. */
    private enum class Wish { Off, Share, TakeIn, Trial }

    private val wish = MutableStateFlow(Wish.Off)
    private val mutableState = MutableStateFlow<ShareState>(ShareState.Off())
    val state: StateFlow<ShareState> = mutableState

    /** The hotspot may be on for a sharing: set before a start is sent, cleared by a word that it is off. */
    private var mayBeOn = false

    /** It was left on by a csqtt that died with the helper. */
    private var past = false

    /** The helper our network was made with, or could not be: another one takes the phone's preference for it back. */
    private val madeWith = MutableStateFlow<ShareHands?>(null)

    /** The phone's networks ours was seen to stand before. */
    private var madeAmong: Set<Any>? = null

    /** The hotspot's name and password as the last helper read them. */
    private var named: Pair<String, String>? = null

    /** The core has the network for what the phone shares by cable or Bluetooth. */
    private var serving = false

    /** A computer was taken out and could not be put back. */
    private var cableIsLost = false

    /** This phone lets no computer be taken out. */
    private val cableIsFast = MutableStateFlow(false)

    /** A computer at the cable goes past the VPN, while no hotspot is on. */
    private val astray = combine(world.cable, world.way, world.vpn, world.hotspotOn) { cable, way, vpn, on ->
        cable != null && way == ShareWay.Other && vpn && on != true
    }.distinctUntilChanged()

    private val mutableCableStuck = MutableStateFlow(false)
    /** Such a computer stays there: no helper is there to take it in, or it came to nothing. */
    val cableStuck: StateFlow<Boolean> = mutableCableStuck

    fun on() = wish.update { if (it == Wish.TakeIn) it else Wish.Share }
    fun off() { wish.value = Wish.Off }
    /** False: there is a wish already, and it stands. */
    fun trial(): Boolean = wish.compareAndSet(Wish.Off, Wish.Trial)

    /** Sharing is asked for, whatever it has come to: the Wi-Fi pause leaves the VPN on meanwhile. */
    val wanted: Flow<Boolean> = wish.combine(mutableState) { wish, _ -> wish.shares }.distinctUntilChanged()
    val isWanted: Boolean get() = wish.value.shares

    private val Wish.shares get() = this == Wish.Share || this == Wish.TakeIn

    /**
     * One sharing after another, for the process' life. The taps change the wish alone, and the last one stands: a
     * sharing goes on until it ends by itself or is no longer wished, is taken down whole, and only then the next begins.
     */
    suspend fun run() {
        if (world.leftOn()) {
            mayBeOn = true
            past = true
            show(ShareState.Lost())
        }
        while (true) {
            val wished = firstOf({ wish.first { it != Wish.Off } }, { rest(); null }) ?: continue
            show(ShareState.Starting)
            val why = firstOf({ share(wished) }, { wish.first { it == Wish.Off }; null })
            // from here on a tap asks for a new sharing; one made during the trial is still to be done
            wish.compareAndSet(wished, Wish.Off)
            withContext(NonCancellable) {
                takeDown(why)
                // after the sharing's end is shown, which would take its place
                sayLost()
            }
        }
    }

    // ---- between two sharings ----

    /** Returns after each change it made. */
    private suspend fun rest() {
        val goes = firstOf({ leftHotspotOff(); false }, { onByHand(); false }, { runOver(); true }, { makeReady() }, { serveOthers(); true }, { takeCable() })
        if (!goes) return
        // here, as nothing makes one meanwhile
        leaveNetwork()
        sayLost()
        (mutableState.value as? ShareState.Off)?.takeIf { it.left }?.let {
            isOff()
            show(ShareState.Off(it.why))
        }
    }

    /** A hotspot csqtt had lost hold of is off by the phone's own word. */
    private suspend fun leftHotspotOff() {
        val before = mutableState.value
        if (!mayBeOn && before !is ShareState.Lost && (before as? ShareState.Off)?.left != true) awaitCancellation()
        offForGood(world.hotspotOn)
        withContext(NonCancellable) {
            isOff()
            show(ShareState.Off(if (before is ShareState.Off) before.why else ShareEnd.HelperGone))
        }
    }

    /**
     * A hotspot the user switches on while our network stands goes out through it, and is shared from its start. Not always:
     * where the phone asks for a mobile network of its own for hotspots, that one's answer may come first ([ShareWorld.way]
     * tells). A living helper starts such a hotspot anew; without one it is not shared, and the next «on» is another try. Nor is one
     * that joined what the phone shares already, past the VPN, and cannot be taken out: started anew it would join it again.
     */
    private suspend fun onByHand() {
        // one that is in our network already was there as the last sharing ended: by the user's word it stays out of it until it was
        // off; where the VPN's end ended it, its devices wait for the VPN
        if (world.network.value && isOn() && (living() != null || world.way.value == ShareWay.Ours)) {
            val byVpn = (mutableState.value as? ShareState.Off)?.why == ShareEnd.VpnOff
            firstOf({ offForGood(world.hotspotOn) }, { if (!byVpn) awaitCancellation(); world.vpn.first { it } })
        }
        val free = combine(world.others, world.cable, cableIsFast) { others, cable, fast -> !others || cable != null && !fast }
        combine(world.runAsked, world.network, world.hotspotOn, world.way, combine(world.helper, free, ::Pair)) { asked, stands, on, way, (hands, free) ->
            asked && stands && on == true && (way == ShareWay.Ours || hands?.alive?.value == true && free)
        }.first { it }
        wish.compareAndSet(Wish.Off, Wish.TakeIn)
    }

    /**
     * Returns when the network has to go: without a run a hotspot in it would have no internet. Never from under one that is on,
     * its devices would go past the VPN: the user is asked to switch it off. A run that comes back at once keeps the network,
     * which nobody could make again without a helper.
     */
    private suspend fun runOver() {
        world.network.first { it }
        while (true) {
            lasts(world.runAsked, false, RUN_GONE_MS)
            val back = firstOf(
                { world.runAsked.first { it }; true },
                { world.hotspotOn.first { it == true }; false },
                { if (living() == null) delay(RUN_OVER_MS); false },
            )
            if (back) continue
            if (isOn()) {
                val now = mutableState.value
                if (now is ShareState.Off && world.way.value != ShareWay.Other) show(ShareState.Off(now.why, left = true))
                val view = living()?.hotspot ?: MutableStateFlow(HotspotView())
                if (firstOf({ world.runAsked.first { it }; true }, { combine(world.hotspotOn, world.helper, view) { _, _, _ -> isOn() }.first { !it }; false })) continue
            } else if (mayBeOn) offForGood(world.hotspotOn)
            if (!world.runAsked.value) return
        }
    }

    /**
     * Android sends what the phone shares by cable or Bluetooth into our network as well: while the VPN is on it goes through the
     * VPN. Returns when the network has to go, as the VPN has nothing for them: at once, for Android 13 looks for another way
     * only as the VPN itself ends ([ShareManager.vpnEnds]).
     */
    private suspend fun serveOthers() {
        val served = combine(world.network, world.others, world.hotspotOn, world.way) { stands, others, on, way -> stands && others && on != true && way == ShareWay.Ours }
        firstOf(
            {
                combine(served, world.vpn) { there, vpn -> there && vpn }.distinctUntilChanged().collectLatest {
                    if (it) {
                        serving = true
                        world.giveCore()
                    } else if (serving) {
                        world.dropCore()
                        serving = false
                    }
                }
            },
            { combine(served, world.vpn) { there, vpn -> there && !vpn }.first { it } },
        )
    }

    /**
     * The network is made while the helper lives, before anybody asks for a sharing: away from any Wi-Fi a phone that ends the
     * helper has none then, and the user's own switch in its settings is enough. As the phone leaves its Wi-Fi for mobile data
     * the place of ours is looked at again: a hotspot that finds the other one first goes past the VPN at each «on».
     */
    private suspend fun makeReady(): Nothing {
        var pause = READY_AGAIN_MS
        var tried: Any? = null
        while (true) {
            val here = combine(world.runAsked, world.helper, world.phoneNetworks) { asked, hands, among ->
                hands?.takeIf { asked && it.alive.value }?.let { it to among }
            }
            val now = combine(here, world.network) { now, stands ->
                now?.takeIf { it.first !== madeWith.value || it.second != madeAmong || !stands }
            }.filterNotNull().first()
            val (hands, among) = now
            // another luck
            if (now != tried) pause = READY_AGAIN_MS
            tried = now
            val free = firstOf(
                {
                    delay(READY_AFTER_MS)
                    // a hotspot that is on keeps the way out it began with. A computer at the cable is taken in by [takeCable]; one that
                    // is in our network is left there, and with the VPN off it is the phone's own business
                    val others = combine(world.others, world.way, world.vpn) { others, way, vpn -> !others || vpn && way != ShareWay.Ours }
                    combine(hands.hotspot, world.hotspotOn, others) { view, on, free -> !view.on && on != true && free }.first { it }
                    hands.idle() != false
                },
                { here.first { it != now }; false },
                { hands.alive.first { !it }; false },
            )
            if (!free) continue
            if (hands === madeWith.value && world.network.value && world.standsFirst()) {
                madeAmong = among
                continue
            }
            closeNetwork()
            var stands = false
            try {
                // one that stands behind the phone's own network would be missed, with nobody there to see it
                stands = firstOf({ world.openNetwork(patient = true) && world.standsFirst() }, { here.first { it != now }; false })
                if (stands) hands.name()?.let { named = it }
            } finally {
                // broken off by something else that happened: it is made another time
                madeWith.value = hands.takeIf { stands }
                madeAmong = among
            }
            if (stands) {
                pause = READY_AGAIN_MS
                continue
            }
            // chance was against it: again, more and more rarely
            world.closeNetwork()
            firstOf({ delay(pause) }, { here.first { it != now } })
            pause *= 2
        }
    }

    private suspend fun closeNetwork() {
        world.closeNetwork()
        madeWith.value = null
    }

    /**
     * The network goes for good. Android 13 leaves a computer with the way out it had, after that one is gone: out and back in,
     * it is given the phone's own.
     */
    private suspend fun leaveNetwork() = withContext(NonCancellable) {
        val hands = living()
        val cable = if (hands != null && othersAreIn()) cableOut(hands) else null
        closeNetwork()
        if (cable != null) putBack(hands!!, cable)
    }

    /**
     * A computer that was at the cable before our network stood keeps the way out it began with. Out of what the phone shares and
     * back in, it goes through ours, with the address it has. [CABLE_TRIES] times at most, each a break of its internet; after
     * [CABLE_CALM_MS] without one gone astray the count is new. A phone that refuses this has «USB-модем» switched off and on, once
     * ([again]).
     */
    private suspend fun takeCable(): Nothing {
        world.helper.flatMapLatest { hands -> hands?.alive?.map { hands.takeIf { _ -> it } } ?: flowOf(null) }.collectLatest { hands ->
            mutableCableStuck.value = hands == null
            if (hands == null) awaitCancellation()
            var tries = 0
            suspend fun takeIn() = withContext(NonCancellable) {
                val name = cableOut(hands)
                if (name != null) putBack(hands, name)
                val went = name != null || cableIsFast.value && again(hands)
                sayLost()
                went
            }
            while (true) {
                val strays = firstOf({ astray.first { it } }, { if (tries == 0 && !cableStuck.value) awaitCancellation(); delay(CABLE_CALM_MS); false })
                if (!strays) {
                    tries = 0
                    mutableCableStuck.value = false
                    continue
                }
                val stands = tries < CABLE_TRIES && firstOf(
                    { combine(world.network, madeWith) { stands, with -> stands && with === hands }.first { it } },
                    { astray.first { !it }; false },
                    { delay(CABLE_WAIT_MS); false },
                )
                if (!stands) {
                    if (!astray.first()) continue
                    mutableCableStuck.value = true
                    // a network that comes late takes it in yet
                    if (tries < CABLE_TRIES) firstOf({ astray.first { !it } }, { world.network.first { it } }) else astray.first { !it }
                    continue
                }
                tries++
                val went = takeIn()
                if (cableIsFast.value) tries = CABLE_TRIES
                if (!went) {
                    // refused, and not just pulled out
                    if (world.cable.value != null) tries = CABLE_TRIES
                } else if (withTimeoutOrNull(CABLE_WAY_MS) { world.way.first { it == ShareWay.Ours } } != null) world.cableTaken()
            }
        }
        awaitCancellation()
    }

    /**
     * The computer sees its cable pulled out and put in: some seconds without internet, and never twice for one. Android 17 finds it the
     * way through our network by itself: that is waited for first.
     */
    private suspend fun again(hands: ShareHands): Boolean {
        if (withTimeoutOrNull(CABLE_WAY_MS) { world.way.first { it == ShareWay.Ours } } != null) return true
        if (world.cable.value == null || !hands.cableAgain()) return false
        withTimeoutOrNull(CABLE_AGAIN_MS) {
            world.cable.first { it == null }
            world.cable.first { it != null }
        }
        if (world.cable.value == null) cableIsLost = true
        return true
    }

    /** The cable's name, if it was there and the phone took it out. */
    private suspend fun cableOut(hands: ShareHands): String? {
        val name = world.cable.value ?: return null
        val done = hands.cable(name, false)
        // no answer: the helper died on it, and may have done it all the same
        val died = !done && withTimeoutOrNull(DEATH_MS) { hands.alive.first { !it } } != null
        if (!done && !died) {
            cableIsFast.value = true
            return null
        }
        val stays = withTimeoutOrNull(WORD_MS) { world.cable.map { it == null }.first { it } } == null
        if (died && !stays) cableIsLost = true
        return name.takeIf { done }
    }

    private suspend fun putBack(hands: ShareHands, name: String) {
        // a helper that died on it may have done it all the same
        val done = hands.cable(name, true)
        val back = withTimeoutOrNull(WORD_MS) { world.cable.first { it != null } } != null
        if (!done && !back) cableIsLost = true
    }

    private fun sayLost() {
        if (cableIsLost) world.cableLost()
        cableIsLost = false
    }

    /**
     * Our network for a hotspot that is about to start, and the core in it. Who is in the network already stays there, and the
     * hotspot joins them. Else it is made anew, and a computer at the cable is taken out first and comes back into the new one,
     * before any hotspot, which goes out where the cable does: without internet for these seconds, and never past the VPN.
     */
    private suspend fun makeWay(hands: ShareHands, trial: Boolean): ShareEnd? {
        if (hands !== madeWith.value || !othersAreIn()) {
            // whole, where a computer is taken out: a tap in the middle would leave it so
            val stands = withContext(if (world.cable.value != null) NonCancellable else EmptyCoroutineContext) {
                val cable = cableOut(hands)
                // one that cannot be taken out would go past the VPN as its network is closed
                if (cable == null && othersAreIn()) return@withContext true
                closeNetwork()
                madeWith.value = hands
                val stands = world.openNetwork()
                if (cable != null) {
                    putBack(hands, cable)
                    if (stands) withTimeoutOrNull(CABLE_WAY_MS) { world.way.first { it == ShareWay.Ours } }
                }
                stands
            }
            if (!stands) return ShareEnd.NoNetwork
        }
        // before the hotspot: the first packet of a guest finds the core
        return ShareEnd.NoCore.takeIf { !trial && !world.giveCore() }
    }

    /** What the phone shares by cable or Bluetooth goes out through our network. */
    private fun othersAreIn() = world.network.value && world.others.value && world.way.value == ShareWay.Ours

    /**
     * Android says «off» for a moment as a hotspot's interface appears, and the phone's settings switch a hotspot off and on
     * again when its name, password or band is saved: an «off» counts once it has lasted.
     */
    private suspend fun offForGood(on: Flow<Boolean?>) = lasts(on, false, OFF_LASTS_MS)

    private suspend fun lasts(flow: Flow<Boolean?>, value: Boolean, ms: Long) {
        flow.distinctUntilChanged().transformLatest {
            if (it == value) {
                delay(ms)
                emit(Unit)
            }
        }.first()
    }

    private fun living(): ShareHands? = world.helper.value?.takeIf { it.alive.value }

    /** A hotspot is on, by the phone's word or the helper's. */
    private fun isOn() = world.hotspotOn.value == true || living()?.hotspot?.value?.on == true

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

    // ---- one sharing ----

    /** Null: as if nothing had been asked for. */
    private suspend fun share(wished: Wish): ShareEnd? {
        // the trial's hotspot goes off again at once
        if (wished == Wish.Trial) return start(trial = true) ?: ShareEnd.Worked
        // a tap may have started the VPN too
        withTimeoutOrNull(VPN_WAIT_MS) { world.vpn.first { it } } ?: return ShareEnd.VpnOff
        return firstOf({ world.vpn.first { !it }; ShareEnd.VpnOff }, { shareNow(wished) })
    }

    private suspend fun shareNow(wished: Wish): ShareEnd? {
        // one that is in our network already is only carried on: switched on by hand, or left on
        if (world.network.value && isOn()) {
            val hands = living()
            val way = if (hands != null) wayOut(hands) else withTimeoutOrNull(WAY_WAIT_MS) { world.way.first { it != ShareWay.None } }
            if (way == ShareWay.Ours) return if (world.giveCore()) goOn() else ShareEnd.NoCore
        }
        // the user's own hotspot: gone again it is left off, and no helper is brought for it
        if (wished == Wish.TakeIn && (!isOn() || living() == null)) return ShareEnd.NotOurs.takeIf { isOn() }
        val lacks = start(trial = false) ?: return goOn()
        // the network the last helper made still stands: the user's own switch is all it takes
        return if (living() == null && world.network.value) alone(lacks) else lacks
    }

    /** With a helper. Null: the hotspot is on, in our network. */
    private suspend fun start(trial: Boolean): ShareEnd? {
        world.bringHelper()?.let { return it }
        // one that is dead already is sent no start: nothing of it can be on
        val hands = living() ?: return ShareEnd.HelperGone
        return firstOf({ hands.alive.first { !it }; ShareEnd.HelperGone }, { through(hands, trial) })
    }

    private suspend fun through(hands: ShareHands, trial: Boolean): ShareEnd? {
        // a hotspot keeps the way out it began with: one that is on is switched off first
        if ((hands.hotspot.value.on || hands.idle() == false) && !switchOff(hands)) return ShareEnd.StillOn
        makeWay(hands, trial)?.let { return it }
        return switchOn(hands, trial)
    }

    /**
     * No helper, and none can be started here: our network stands, and the user switches the hotspot on. Behind the phone's own
     * network it would take no hotspot however often one is switched on: then it is [lacks] that has to be put right.
     */
    private suspend fun alone(lacks: ShareEnd): ShareEnd {
        if (!world.standsFirst()) return lacks
        if (!world.giveCore()) return ShareEnd.NoCore
        // a start sent before the helper went may bring it on yet
        if (!isOn() && mayBeOn) withTimeoutOrNull(START_LATEST_MS) { world.hotspotOn.first { it == true } }
        // null: no hotspot is on
        val way = combine(world.hotspotOn, world.way) { on, way -> if (on == true) way else null }
        val why = firstOf(
            {
                val last = way.first {
                    if (it == ShareWay.Other && !world.standsFirst()) return@first true
                    // nothing is asked about a hotspot that is on until the phone has said where it goes
                    if (it == null || it == ShareWay.Other) show(ShareState.ByHand(alone = true, strayed = it != null))
                    it == ShareWay.Ours
                }
                lacks.takeIf { last != ShareWay.Ours }
            },
            { world.network.first { !it }; ShareEnd.NetworkLost },
            { lasts(way.map { it == ShareWay.None }, true, WAY_WAIT_MS); ShareEnd.NoWay },
            { world.sleepThrough(IDLE_MS); if (isOn()) missed(world.way.value) else ShareEnd.NotSwitchedOn },
        )
        return why ?: goOn()
    }

    /** The hotspot is on, in our network, and its packets go to the core: until something ends that. The helper may go and another come. */
    private suspend fun goOn(): ShareEnd {
        mayBeOn = true
        past = false
        world.keepMayBeOn(true)
        while (true) {
            val hands = living()
            val end = if (hands != null) firstOf(
                { hands.alive.first { !it }; null },
                { offForGood(hands.hotspot.map { it.on }); ShareEnd.HotspotOff },
                { hands.hotspot.first { it.on && it.way == ShareWay.Other }; ShareEnd.NotOurs },
                { world.network.first { !it }; ShareEnd.NetworkLost },
                { idle(hands); ShareEnd.Idle },
                { showOn(hands) },
            ) else {
                show(ShareState.On(null, named?.first, named?.second))
                firstOf(
                    { world.helper.filterNotNull().first { it.alive.value }; null },
                    { offForGood(world.hotspotOn); isOff(); ShareEnd.HotspotOff },
                    // the phone's settings do that as a name or a password is saved, and nobody can read the new ones
                    { world.hotspotOn.first { it == false }; world.hotspotOn.first { it == true }; named = null; null },
                    { world.way.first { it == ShareWay.Other }; ShareEnd.NotOurs },
                    // on, and the phone does not say where to: nobody can tell that it is shared
                    { lasts(combine(world.hotspotOn, world.way) { on, way -> on == true && way == ShareWay.None }, true, WAY_WAIT_MS); ShareEnd.NoWay },
                    { world.network.first { !it }; ShareEnd.NetworkLost },
                )
            }
            if (end != null) return end
        }
    }

    private suspend fun showOn(hands: ShareHands): Nothing {
        var on = false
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
            if (attempt > 0) makeWay(hands, trial)?.let { return it }
            mayBeOn = true
            world.keepMayBeOn(true)
            // a phone that refuses on 5 GHz may start on 2.4
            val way = start(hands, band24 = false) ?: start(hands, band24 = true) ?: return if (trial) ShareEnd.Refused else byHand(hands)
            if (way == ShareWay.Ours) return null
            if (!switchOff(hands)) return ShareEnd.StillOn
            last = way
            // a phone that says it goes past ours does so within a second: chance may be against it more than once
            if (way != ShareWay.Other && attempt > 0) return missed(way)
        }
        return missed(last)
    }

    /** The end of a hotspot that is on and not in our network: past the VPN is said only of one seen there while the network stood. */
    private fun missed(way: ShareWay?): ShareEnd = when {
        !world.network.value -> ShareEnd.NetworkLost
        way == ShareWay.Other -> if (world.others.value) ShareEnd.NotOursBeside else ShareEnd.NotOurs
        else -> ShareEnd.NoWay
    }

    /** The hotspot's way out, None if the phone did not say in time or our network is gone; null: the phone did not start it. */
    private suspend fun start(hands: ShareHands, band24: Boolean): ShareWay? = if (hands.start(band24) == 0) wayOut(hands) else null

    private suspend fun byHand(hands: ShareHands): ShareEnd? {
        show(ShareState.ByHand())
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
     * instead of going past the VPN. Without a helper the network is left standing, as nobody could make another.
     */
    private suspend fun takeDown(why: ShareEnd?) {
        val hands = living()
        if (mayBeOn || world.network.value && isOn()) {
            show(ShareState.Stopping)
            if (hands == null || !switchOff(hands)) {
                world.dropCore()
                if (!world.network.value) closeNetwork()
                show(
                    if (past) ShareState.Lost(why.takeIf { it == ShareEnd.NeedsWifi || it == ShareEnd.NotSetUp || it in DEBUGGING_ENDS })
                    // one that goes past the VPN is told of as such, not as one without internet
                    else ShareState.Off(why, left = world.network.value && world.hotspotOn.value != false && world.way.value != ShareWay.Other),
                )
                return
            }
        }
        when {
            // a computer at the cable goes on through the VPN
            world.vpn.value && othersAreIn() -> {
                serving = true
                // or [serveOthers] would take the core away for a moment, and its connections with it
                withTimeoutOrNull(WORD_MS) { world.hotspotOn.first { it != true } }
            }
            living() == null && world.runAsked.value -> world.dropCore()
            else -> leaveNetwork()
        }
        show(ShareState.Off(why))
    }

    companion object {
        const val IDLE_MS = 5 * 60_000L
        private const val VPN_WAIT_MS = 30_000L
        private const val WAY_WAIT_MS = 10_000L
        private const val WAY_TRIES = 4
        private const val OFF_WAIT_MS = 10_000L
        private const val OFF_TRIES = 2
        private const val OFF_LASTS_MS = 10_000L
        private const val START_LATEST_MS = 5_000L
        private const val RUN_OVER_MS = 5_000L
        /** A run that ends, and not a word between two of its states. */
        private const val RUN_GONE_MS = 500L
        private const val READY_AFTER_MS = 1_000L

        /** The first pause after a network that does not stand first; each next one is twice as long. */
        private const val READY_AGAIN_MS = 10_000L
        private const val LOOK_MS = 250L
        private const val CABLE_TRIES = 2
        /** Android says where a computer goes within a second. */
        private const val CABLE_WAY_MS = 5_000L
        /** For our network to stand. */
        private const val CABLE_WAIT_MS = 15_000L
        private const val CABLE_AGAIN_MS = 20_000L
        private const val CABLE_CALM_MS = 60_000L
        /** Android's word of what it shares comes this much later at most, to an app that is not in front. */
        private const val WORD_MS = 2_000L
        /** Its death is told this much later at most than its silence. */
        private const val DEATH_MS = 300L
    }
}

/** What the phone's debugging stood in the way with: the set-up says what to do. */
internal val DEBUGGING_ENDS = setOf(ShareEnd.NeedsDebugging, ShareEnd.DebuggingUnseen, ShareEnd.NoPort, ShareEnd.NoAnswer)

/**
 * Android's hotspot is told of the phone's networks one by one as it starts, takes the default one if that comes before
 * ours, and since Android 14 does not look again: its guests would go past the VPN. The order is the phone's, by chance and
 * fixed for as long as a network stands: behind a Wi-Fi that drew a low place ours may need hundreds of tries until that
 * Wi-Fi is joined anew. So before any hotspot is on ours is made anew until it stands [first], for [lasts] ms at most. Null: no network came; else whether ours stands first.
 */
internal suspend fun openStandingFirst(lasts: Long, now: () -> Long, open: suspend () -> Boolean, first: suspend () -> Boolean, close: suspend () -> Unit): Boolean? {
    val until = now() + lasts
    while (true) {
        if (!open()) return null
        if (first()) return true
        if (now() >= until) return false
        close()
    }
}

/** Somebody waits. */
internal const val FIRST_MS = 3_000L
internal const val FIRST_PATIENT_MS = 30_000L
