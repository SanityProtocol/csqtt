package com.csqtt.client

/**
 * Card p3-vk-refusal-codes (the operator, 2026-11-28): VK's answers that say the ACCOUNT cannot be used, and what each
 * means — the same whether the app asked VK (`calls.start`, «Через API») or the core did (`messages.getCallToken`,
 * «В обход API»: its fatal ERROR event `VK_ACCOUNT_<code>`). Asking again helps with none of them; every other code is a
 * failure that may pass (flood control, a busy server) and is asked again. The core's list is the same six codes
 * (rust-client/vk_js_calls.rs, `VkAccountUnusable`): VkRefusalTest reads it there.
 *
 * [erases]: the token can never work again, and goes from where it is still held. [cause]: what the run stops with
 * when it has no other account to go on with — what happened and what to do (StopCause).
 */
internal enum class VkRefusal(val erases: Boolean, val cause: String) {
    /** 4, 5, 27, 28: the token is dead, or is no user's. Only a new sign-in gives one that works. Also: no token at all. */
    TokenDead(erases = true, cause = StopCause.VK_SIGN_IN_AGAIN),

    /** 17: VK asks the account's owner to confirm it. The account is theirs still: never erased. */
    ConfirmNeeded(erases = false, cause = StopCause.VK_CONFIRM_ACCOUNT),

    /**
     * 18: the page is deleted or blocked. Kept (the operator: «Keep it»): an erase cannot be undone, and a page its
     * owner restores may answer to the same token; if VK then calls the token dead, that answer erases it.
     */
    Blocked(erases = false, cause = StopCause.VK_ACCOUNT_BLOCKED);

    /** The log's line of the refusal, for the user's own account. */
    val logLine: String get() = if (this == TokenDead) "[ERR] Токен VK недействителен · войдите снова" else "[ERR] $cause"

    companion object {
        /** The core's ERROR event code is this and VK's number: `VK_ACCOUNT_18`. */
        private const val EVENT = "VK_ACCOUNT_"

        /** What VK's error [code] says of the account; null for a code that says nothing of it. */
        fun of(code: Int): VkRefusal? = when (code) {
            4, 5, 27, 28 -> TokenDead
            17 -> ConfirmNeeded
            18 -> Blocked
            else -> null
        }

        /** What the core's ERROR event [code] says of its account; null for any other event. */
        fun ofEvent(code: String): VkRefusal? =
            code.takeIf { it.startsWith(EVENT) }?.removePrefix(EVENT)?.toIntOrNull()?.let(::of)
    }
}
