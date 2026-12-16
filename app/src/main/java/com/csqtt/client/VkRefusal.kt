package com.csqtt.client

/**
 * Card p3-vk-refusal-codes (the operator, 2026-11-28): VK's answers that say the ACCOUNT cannot be used, and what each
 * means. Since card p3-vk-account-entry only the core asks VK (`messages.getCallToken`, in both ways of «Звонки VK»: its
 * fatal ERROR event `VK_ACCOUNT_<code>`); a web session that ended at a mint is a dead token too. Asking again helps with none of them; every other code is a
 * failure that may pass (flood control, a busy server) and is asked again. The core's list is the same six codes
 * (rust-client/vk_account.rs, `UNUSABLE_CODES`): VkRefusalTest reads it there.
 *
 * [dead]: the account cannot make the calls any more — its token is dead, or its page is gone. It stays on the phone,
 * marked in «Аккаунты VK», and is no longer the selected one: the user picks another (card p3-vk-phone-account; the
 * operator, 2026-12-01: «keep it, flag red … ask the user to select a different account»). [cause]: what the run stops
 * with — what happened and what to do (StopCause).
 */
internal enum class VkRefusal(val dead: Boolean, val cause: String) {
    /** 4, 5, 27, 28: the token is dead, or is no user's. Another account, or a new sign-in to this one, is the way on. */
    TokenDead(dead = true, cause = StopCause.VK_ACCOUNT_REFUSED),

    /** 17: VK asks the account's owner to confirm it. The account is theirs still, and stays the selected one. */
    ConfirmNeeded(dead = false, cause = StopCause.VK_CONFIRM_ACCOUNT),

    /**
     * 18: the page is deleted or blocked. Marked and unselected as a dead token's account is, and the stop says the
     * same (the operator, 2026-12-01: «Красным, как недействительный», «Как у недействительного»; until then it stayed
     * the selected one). The log's line keeps the reason. Picked again, it is tried again: a page its owner restored
     * may answer to the same token.
     */
    Blocked(dead = true, cause = StopCause.VK_ACCOUNT_REFUSED),

    /** VK was not asked: the phone holds no VK account. Not one of VK's answers ([of] never gives it). */
    NoAccount(dead = false, cause = StopCause.VK_SIGN_IN),

    /**
     * VK was not asked: the phone holds accounts and none of them is selected — VK refused the one that was, or it
     * was deleted. The list is where one is picked (the review's F3 of p3-vk-phone-account); not one of VK's answers.
     */
    NotSelected(dead = false, cause = StopCause.VK_CHOOSE_ACCOUNT);

    /** The log's line of the refusal, for the user's own account: the reason, which two of them share one [cause] without, and what to do. */
    val logLine: String get() = when (this) {
        TokenDead -> "[ERR] Токен VK недействителен · выберите другой аккаунт VK"
        Blocked -> "[ERR] Аккаунт VK удалён или заблокирован · выберите другой аккаунт VK"
        else -> "[ERR] $cause"
    }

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
