package com.csqtt.client

/**
 * Card p3-small-262: a start got no way into the calls because the phone's network does not let it through. The run stays
 * on and its core is started again by itself ([CallsWait.pauseMs]); the card names [whom] did not answer and [way], what
 * the person can do meanwhile. Never for a refusal: VK or Dion saying no ends the run as before.
 */
internal data class CallsWait(val whom: Whom, val way: Way = Way.None) {
    /** [line]: under the state on «Главная» and in the notification; [title] and [text]: the card of «Список»; [log]: «Логи». */
    enum class Whom(val label: String, val line: String, val title: String, val text: String, val log: String) {
        Vk(
            "Ожидание VK", "Эта сеть не пускает в звонки без входа в VK. CSQTT пробует снова сам.",
            "Сеть не пускает в звонки VK", "Из этой сети не войти в звонки без входа в VK. CSQTT пробует снова сам.",
            "[VK] Сеть не пускает гостя",
        ),
        Dion(
            "Ожидание Dion", "Эта сеть не пускает к Dion. CSQTT пробует снова сам.",
            "Сеть не пускает к Dion", "CSQTT пробует снова сам.",
            "[DION] Сеть не пускает к Dion",
        ),

        /** «С сервера» got no answer of the server, and the own call the run went on with none either. */
        Server(
            "Ожидание сервера", "Сервер не отвечает из этой сети. CSQTT пробует снова сам.",
            "Сервер не отвечает", "CSQTT пробует снова сам.",
            "[СЕТЬ] Сервер не отвечает, и сеть не пускает в звонки",
        ),
    }

    enum class Way {
        /** «Авто» with no VK account on the phone: «Войти в VK». */
        SignIn,

        /** «Без входа»: «Включить «Авто»». */
        ToAuto,

        /** Dion: «Выбрать VK», where the profile has VK. */
        ToVk,

        /** «Авто» whose links hold none an account could join. */
        None,
    }

    val line: String
        get() = if (whom == Whom.Vk && way == Way.None) "Эта сеть не пускает в звонки VK. CSQTT пробует снова сам." else whom.line

    val text: String
        get() = if (whom == Whom.Vk && way == Way.None) "CSQTT пробует снова сам." else whom.text

    companion object {
        private val PAUSES_S = longArrayOf(5, 15, 30, 60, 120, 300)

        /** The pause after try [tries] (from 0) since the wait or the network began; the last one goes on. */
        fun pauseMs(tries: Int): Long = PAUSES_S[tries.coerceIn(PAUSES_S.indices)] * 1_000L

        /** The screen's coming on shortens only a pause the person would notice. */
        fun screenHurries(tries: Int): Boolean = tries > 0 && pauseMs(tries - 1) >= 60_000L
    }
}

/**
 * «С сервера» that goes on as «Свой звонок» ([serverFallbackParams]): what the run had before, so that a wait's next try
 * asks the server first again, and why the server gave nothing ([away]: no answer; [stop]: the stop that says so).
 */
data class BeforeFallback(val params: TunnelParams, val away: Boolean, val stop: String)

/** [params] as «С сервера» again, with what the run learnt since; itself when it did not come from there. */
internal fun backToServer(params: TunnelParams): TunnelParams {
    val before = params.beforeFallback?.params ?: return params
    return params.copy(
        vkHashMode = before.vkHashMode, vkAuthMode = before.vkAuthMode, vkHashes = before.vkHashes,
        vkAccount = before.vkAccount, vkAccessToken = before.vkAccessToken, serverFallback = false, beforeFallback = null,
    )
}
