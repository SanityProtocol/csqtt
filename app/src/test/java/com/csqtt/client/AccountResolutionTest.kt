package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The account a start goes with (card p3-vk-account-entry, plan VK-ACCOUNT-ENTRY §2.1, §3.2; TunnelService.resolveAccount):
 * a minted or pasted token starts it; a refusal stops it with what VK said; a mint with no answer starts on the last
 * token the phone holds — the core renews it through VK_TOKEN_NEEDED — and fails only with no token at all.
 */
class AccountResolutionTest {
    private val hashes = "a".repeat(20) + "," + "b".repeat(20)

    @Test
    fun `a minted or a pasted token starts the run, with the hashes in «По хешам» alone`() {
        assertEquals(
            AccountResolution.Ok(hashes, "111", "minted"),
            AccountResolution.of(VkAccess.Hashes, hashes, "111", SettingsStore.FreshToken.Minted("minted"), ""),
        )
        assertEquals(
            AccountResolution.Ok("", "111", "pasted"),
            AccountResolution.of(VkAccess.Around, hashes, "111", SettingsStore.FreshToken.Held("pasted"), ""),
        )
    }

    @Test
    fun `a mint with no answer starts on the token the phone holds`() {
        val unavailable = SettingsStore.FreshToken.Unavailable("timeout")
        assertEquals(AccountResolution.Ok("", "111", "last"), AccountResolution.of(VkAccess.Around, hashes, "111", unavailable, "last"))
        assertEquals(AccountResolution.Ok(hashes, "111", "last"), AccountResolution.of(VkAccess.Hashes, hashes, "111", unavailable, "last"))
        assertEquals(AccountResolution.Failed(null, "timeout"), AccountResolution.of(VkAccess.Around, hashes, "111", unavailable, ""))
    }

    @Test
    fun `a refusal stops the start with what VK said`() {
        assertEquals(
            AccountResolution.Failed(VkRefusal.TokenDead),
            AccountResolution.of(VkAccess.Hashes, hashes, "111", SettingsStore.FreshToken.Refused(VkRefusal.TokenDead), "last"),
        )
        assertEquals(
            AccountResolution.Failed(VkRefusal.NoAccount),
            AccountResolution.of(VkAccess.Around, hashes, "", SettingsStore.FreshToken.Refused(VkRefusal.NoAccount), ""),
        )
    }
}
