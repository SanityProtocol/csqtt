package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * B5h1 (B3): a VK-call recovery that meets an account VK refused (or none at all) stops the run with what to do once no
 * call of the run is left, instead of leaving the core on a dead call that it reconnects to forever. While some calls
 * live they carry the run (review F1); a transient failure keeps it; a pool with live hashes serves on (B5e3b). (A
 * recovery runs only while the run's own profile is the active one.) Card p3-vk-refusal-codes: an account to confirm
 * (17) and a blocked page (18) stop it the same way, each with its own sentence — not after 15 minutes of asking.
 */
class TokenInvalidStopsRunTest {
    private val hash = "H".repeat(20)

    private fun outcome(
        hashes: String?,
        refusal: VkRefusal?,
        autoJs: Boolean = false,
        tokenFromLink: Boolean = false,
        runHasLiveHashes: Boolean = false,
    ) = recoveryOutcome(hashes, autoJs, refusal, tokenFromLink, runHasLiveHashes)

    @Test
    fun `an invalid token with no live call left stops the run and asks for another account`() {
        assertEquals(RecoveryOutcome.Stop("VK не принял аккаунт: выберите другой аккаунт VK"), outcome(hashes = null, refusal = VkRefusal.TokenDead))
        // no account to ask with: a sign-in is the way to one
        assertEquals(RecoveryOutcome.Stop("Войдите в VK заново"), outcome(hashes = null, refusal = VkRefusal.NoAccount))
    }

    @Test
    fun `an account to confirm and a blocked page stop the run at once, each with what to do`() {
        assertEquals(
            RecoveryOutcome.Stop("VK требует подтвердить аккаунт: откройте VK и подтвердите вход"),
            outcome(hashes = null, refusal = VkRefusal.ConfirmNeeded),
        )
        assertEquals(
            RecoveryOutcome.Stop("Аккаунт VK удалён или заблокирован: войдите в другой аккаунт"),
            outcome(hashes = null, refusal = VkRefusal.Blocked),
        )
    }

    @Test
    fun `a link's refused token asks the owner for a new link, whatever VK said of it`() {
        for (refusal in VkRefusal.entries) {
            assertEquals(
                RecoveryOutcome.Stop("Ссылка устарела: попросите у владельца новую"),
                outcome(hashes = null, refusal = refusal, tokenFromLink = true),
            )
        }
    }

    @Test
    fun `while other calls of the run live, a refused account keeps the run on them`() {
        for (refusal in VkRefusal.entries) {
            assertEquals(RecoveryOutcome.KeepRunning, outcome(hashes = null, refusal = refusal, runHasLiveHashes = true))
        }
    }

    @Test
    fun `a transient failure keeps the run for the next dead call to try again`() {
        assertEquals(RecoveryOutcome.KeepRunning, outcome(hashes = null, refusal = null))
    }

    @Test
    fun `new hashes restart the core, a pool's live ones included whatever the token`() {
        // the pool path returns its live hashes even when VK refused the token (VkHashPool, B5e3b)
        assertEquals(RecoveryOutcome.Restart, outcome(hashes = hash, refusal = null))
        assertEquals(RecoveryOutcome.Restart, outcome(hashes = "", refusal = null, autoJs = true))
    }

    @Test
    fun `an empty set stops the run with its cause`() {
        assertEquals(RecoveryOutcome.Stop("Не осталось рабочих VK-хешей"), outcome(hashes = " ", refusal = null))
    }
}
