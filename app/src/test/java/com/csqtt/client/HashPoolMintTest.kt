package com.csqtt.client

import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** D6 (a1), B5e3b: the owner's pool is filled with as few `calls.start` as it lacks, and kept per VPS record. */
class HashPoolMintTest {
    private fun hash(c: Char) = c.toString().repeat(20)

    /** A fake VK: hands out [results] in order and counts the calls made. */
    private class FakeVk(vararg results: VkApiResult<VkApi.StartedCall>) {
        private val queue = ArrayDeque(results.toList())
        var calls = 0
        suspend fun mint(): VkApiResult<VkApi.StartedCall> {
            calls++
            return queue.removeFirstOrNull() ?: VkApiResult.Failed("no more")
        }
    }

    private fun ok(hash: String) = VkApiResult.Ok(VkApi.StartedCall(callId = "c-$hash", hash = hash, joinLink = ""))

    @Test fun aFullPoolMintsNothing() = runTest {
        val vk = FakeVk()
        val fill = VkHashPool.fill(listOf(hash('A'), hash('B')), dead = null, target = 2, mint = vk::mint)
        assertEquals(listOf(hash('A'), hash('B')), fill.hashes)
        assertEquals(0, vk.calls)
        assertEquals(0, fill.minted)
    }

    @Test fun onlyTheMissingOnesAreMintedAfterTheKeptOnes() = runTest {
        val vk = FakeVk(ok(hash('C')), ok(hash('D')))
        val fill = VkHashPool.fill(listOf(hash('A')), dead = null, target = 3, mint = vk::mint)
        assertEquals(listOf(hash('A'), hash('C'), hash('D')), fill.hashes)
        assertEquals(2, vk.calls)
        assertEquals(2, fill.minted)
    }

    @Test fun aDeadHashIsReplacedAndTheOthersKeepTheirPlace() = runTest {
        val vk = FakeVk(ok(hash('Z')))
        val fill = VkHashPool.fill(listOf(hash('A'), hash('B'), hash('C')), dead = hash('B'), target = 3, mint = vk::mint)
        assertEquals(listOf(hash('A'), hash('C'), hash('Z')), fill.hashes)
        assertEquals(1, vk.calls)
    }

    @Test fun aLargerPoolNeverShrinks() = runTest {
        val vk = FakeVk()
        val pool = listOf(hash('A'), hash('B'), hash('C'))
        assertEquals(pool, VkHashPool.fill(pool, dead = null, target = 1, mint = vk::mint).hashes)
        assertEquals(0, vk.calls)
    }

    @Test fun aDeadHashInAPoolAboveTheTargetIsReplacedToo() = runTest {
        // the owner ran at 30 workers, then lowered to 20: the pool keeps 3, and a dead one is still replaced (review F1)
        val vk = FakeVk(ok(hash('Z')))
        val fill = VkHashPool.fill(listOf(hash('A'), hash('B'), hash('C')), dead = hash('B'), target = 2, mint = vk::mint)
        assertEquals(listOf(hash('A'), hash('C'), hash('Z')), fill.hashes)
        assertEquals(1, vk.calls)
    }

    @Test fun anInvalidTokenStopsMintingAndKeepsTheLivePool() = runTest {
        val vk = FakeVk(VkApiResult.ApiError(5, "User authorization failed"), ok(hash('C')))
        val fill = VkHashPool.fill(listOf(hash('A')), dead = null, target = 3, mint = vk::mint)
        assertEquals(VkRefusal.TokenDead, fill.refusal)
        assertEquals(listOf(hash('A')), fill.hashes)
        assertEquals(1, vk.calls)
    }

    @Test fun anAccountToConfirmAndABlockedPageStopMintingTheSameWay() = runTest {
        // card p3-vk-refusal-codes: VK will not have the account, whichever of its answers says so; the fill says which
        for ((code, refusal) in listOf(17 to VkRefusal.ConfirmNeeded, 18 to VkRefusal.Blocked, 27 to VkRefusal.TokenDead)) {
            val vk = FakeVk(ok(hash('M')), VkApiResult.ApiError(code, "refused"), ok(hash('C')))
            val fill = VkHashPool.fill(listOf(hash('A')), dead = null, target = 4, mint = vk::mint)
            assertEquals("code $code", refusal, fill.refusal)
            assertEquals("what it made before the refusal stays", listOf(hash('A'), hash('M')), fill.hashes)
            assertEquals(1, fill.minted)
            assertEquals("no call is asked after the refusal", 2, vk.calls)
            assertEquals(listOf("код=$code refused"), fill.errors)
        }
    }

    @Test fun otherErrorsAreLoggedAndTheNextSlotIsTried() = runTest {
        val vk = FakeVk(VkApiResult.Failed("timeout"), VkApiResult.ApiError(9, "Flood control"), ok(hash('C')))
        val fill = VkHashPool.fill(emptyList(), dead = null, target = 3, mint = vk::mint)
        assertNull("flood control says nothing of the account", fill.refusal)
        assertEquals(listOf(hash('C')), fill.hashes)
        assertEquals(listOf("timeout", "код=9 Flood control"), fill.errors)
        assertTrue("no hash in a log line", fill.errors.none { hash('C') in it })
    }

    @Test fun aRepeatedOrBlankHashIsNotKeptTwice() = runTest {
        val vk = FakeVk(ok(hash('A')))
        val fill = VkHashPool.fill(listOf(hash('A'), " ", hash('A')), dead = null, target = 2, mint = vk::mint)
        assertEquals(listOf(hash('A')), fill.hashes)
    }

    /**
     * Card p3-vk-run-account: VK refuses the run's own account in the middle of a recovery's fill and the account
     * stored by now takes the fill over. Run through what the service runs (TunnelService.resolveAutoHashes):
     * RunKeeps.mint for the two attempts and VkHashPool.ask for what each is asked, with VK's answers given and the
     * fill counted as VkAutoCallsManager.fillPool counts it. The pool ends at the size an unbroken fill gives it.
     * [workers] at 20 need two calls.
     */
    private suspend fun takenOver(pool: List<String>, dead: String?, refused: FakeVk, next: FakeVk, workers: Int = 20): List<String> {
        val vk = mapOf("refused" to refused, "next" to next)
        val minted = RunKeeps.mint("refused", own = true, refusal = VkHashPool.Fill::refusal, stored = { "next" }) { account, left ->
            val ask = VkHashPool.ask(pool, dead, left)
            val target = VkAutoCallsManager.poolTarget(workers, VkHashPool.alive(ask.pool, ask.dead).size, ask.extra)
            VkHashPool.fill(ask.pool, ask.dead, target, vk.getValue(account)::mint)
        }
        assertEquals("the account that filled the pool is the run's from here", "next", minted.account)
        return minted.made.hashes
    }

    @Test fun aFillAsksForThePoolAsItIsAndATakeOverForWhatIsLeftAndOwed() {
        val pool = listOf(hash('A'), hash('B'), hash('C'))
        assertEquals(VkHashPool.Ask(pool, hash('B'), 0), VkHashPool.ask(pool, hash('B'), left = null))
        // the refused account dropped the dead call and made nothing: one call is owed, and nothing more is dropped
        val left = VkHashPool.Fill(listOf(hash('A'), hash('C')), minted = 0, refusal = VkRefusal.TokenDead, errors = emptyList())
        assertEquals(VkHashPool.Ask(listOf(hash('A'), hash('C')), null, 1), VkHashPool.ask(pool, hash('B'), left))
    }

    @Test fun theAccountThatTakesAFillOverReplacesTheDeadCallOfAPoolAboveItsTarget() = runTest {
        // three calls where two are needed, one of them dead: the pool never shrinks, also across the two accounts
        val refused = FakeVk(VkApiResult.ApiError(5, "User authorization failed"))
        val next = FakeVk(ok(hash('Z')), ok(hash('Y')))
        val pool = listOf(hash('A'), hash('B'), hash('C'))
        assertEquals(listOf(hash('A'), hash('C'), hash('Z')), takenOver(pool, dead = hash('B'), refused, next))
        assertEquals("one call was owed, one is made", 1, next.calls)
        assertEquals(1, VkHashPool.owed(pool, listOf(hash('A'), hash('C'))))
    }

    @Test fun aBlockedOrUnconfirmedAccountIsTakenOverAsADeadTokenIs() = runTest {
        // card p3-vk-refusal-codes: «go on with the stored account» fires on 17 and 18 too
        for (code in listOf(17, 18)) {
            val refused = FakeVk(VkApiResult.ApiError(code, "refused"))
            val next = FakeVk(ok(hash('Z')), ok(hash('Y')))
            val pool = listOf(hash('A'), hash('B'), hash('C'))
            assertEquals("code $code", listOf(hash('A'), hash('C'), hash('Z')), takenOver(pool, dead = hash('B'), refused, next))
            assertEquals(1, refused.calls)
            assertEquals(1, next.calls)
        }
    }

    @Test fun theAccountThatTakesAFillOverFillsAShortPoolToWhatTheStreamsNeed() = runTest {
        // the only call died: the streams need two
        val refused = FakeVk(VkApiResult.ApiError(5, "User authorization failed"))
        val next = FakeVk(ok(hash('Z')), ok(hash('Y')), ok(hash('X')))
        assertEquals(listOf(hash('Z'), hash('Y')), takenOver(listOf(hash('A')), dead = hash('A'), refused, next))
        assertEquals(2, next.calls)
    }

    @Test fun whatTheRefusedAccountMadeBeforeVkRefusedItIsKept() = runTest {
        // a token that died between two of its own calls: its first call stays in the pool, the next account adds one
        val refused = FakeVk(ok(hash('M')), VkApiResult.ApiError(5, "User authorization failed"))
        val next = FakeVk(ok(hash('Z')), ok(hash('Y')))
        assertEquals(listOf(hash('M'), hash('Z')), takenOver(listOf(hash('A')), dead = hash('A'), refused, next))
        assertEquals(1, next.calls)
        val pool = listOf(hash('A'), hash('B'))
        assertEquals("nothing is owed to a pool that lost nothing", 0, VkHashPool.owed(pool, pool + hash('M')))
        // a pool is counted as a fill counts it: without blanks and repeats
        assertEquals(0, VkHashPool.owed(listOf(hash('A'), " ", hash('A')), listOf(hash('A'))))
    }

    // An owner on profile 2 that holds its server's panel address, web password and secret path (the panel button's
    // fields) — its own since the store's step 15 — and links VPS record 2, the SSH access to the same box.
    private fun ownerWithPanel(extra: String = "") = load(
        """{"strings": {"peer_2": "203.0.113.2", "deploy_ip_2": "203.0.113.2", "server_panel_host_2": "203.0.113.2",
                        "server_web_password_encrypted_2": "e", "server_secret_path_uuid_2": "/0f0e-uuid/" $extra},
            "ints": {"server_web_port_2": 46102, "vps_ref_2": 2, "active_profile": 2}}""",
    )

    private val webPassword = { _: Int -> "web-pass" }

    @Test fun theOwnersProfileWithItsPanelFieldsGetsAPool() {
        val panel = SettingsStore.poolPanelOf(ownerWithPanel(), 2, webPassword)
        assertEquals(PoolPanel(2, "203.0.113.2", 46102, "0f0e-uuid", "web-pass"), panel)
        assertFalse("the password is never printed", "web-pass" in panel.toString())
        // the password asked for is the profile's own
        assertEquals("of 2", SettingsStore.poolPanelOf(ownerWithPanel(), 2) { "of $it" }?.webPassword)
    }

    @Test fun noPoolForALinkProfileOrAProfileWithoutItsPanel() {
        val link = ownerWithPanel().apply { this[androidx.datastore.preferences.core.booleanPreferencesKey("csqtt_link_mode_2")] = true }
        assertNull(SettingsStore.poolPanelOf(link, 2, webPassword))
        assertNull(SettingsStore.poolPanelOf(ownerWithPanel(), 2) { "" })
        assertNull(SettingsStore.poolPanelOf(ownerWithPanel().apply { remove(stringPreferencesKey("server_secret_path_uuid_2")) }, 2, webPassword))
        assertNull(SettingsStore.poolPanelOf(ownerWithPanel().apply { remove(stringPreferencesKey("server_panel_host_2")) }, 2, webPassword))
        assertNull("a profile that holds no server", SettingsStore.poolPanelOf(ownerWithPanel(), 3, webPassword))
        // the VPS record's address is the SSH access, and no panel's: a profile is not given a panel by its record
        val recordOnly = ownerWithPanel().apply { remove(stringPreferencesKey("server_panel_host_2")) }
        assertEquals("203.0.113.2", recordOnly[stringPreferencesKey("deploy_ip_2")])
        assertNull(SettingsStore.poolPanelOf(recordOnly, 2, webPassword))
    }

    @Test fun thePoolIsTheProfilesOutlivesItsVpsRecordAndNeverRevivesADeletedProfile() {
        val prefs = ownerWithPanel()
        assertTrue(SettingsStore.writeVkPool(prefs, 2, listOf(hash('A'), hash('B'))))
        assertEquals("${hash('A')},${hash('B')}", prefs[stringPreferencesKey("server_vk_pool_2")])
        assertEquals(listOf(hash('A'), hash('B')), SettingsStore.vkPoolOf(prefs, 2))
        assertTrue(SettingsStore.writeVkPool(prefs, 2, emptyList()))
        assertNull(prefs[stringPreferencesKey("server_vk_pool_2")])
        // card p3-server-data: the VPS forgotten — the phone no longer signs in to the box by SSH — the profile still
        // holds its server: the panel, the pool, the hand-over
        assertTrue(SettingsStore.writeVkPool(prefs, 2, listOf(hash('A'))))
        SettingsStore.deleteVpsKeys(prefs, 2)
        assertNull(SettingsStore.linkedVps(prefs, 2))
        assertEquals(PoolPanel(2, "203.0.113.2", 46102, "0f0e-uuid", "web-pass"), SettingsStore.poolPanelOf(prefs, 2, webPassword))
        assertEquals(listOf(hash('A')), SettingsStore.vkPoolOf(prefs, 2))
        assertTrue(SettingsStore.writeVkPool(prefs, 2, listOf(hash('A'), hash('C'))))
        // the profile deleted: its pool goes with it, and a fill that ends after the deletion does not bring it back
        SettingsStore.deleteProfileKeys(prefs, 2)
        assertNull(SettingsStore.poolPanelOf(prefs, 2, webPassword))
        assertFalse(SettingsStore.writeVkPool(prefs, 2, listOf(hash('A'))))
        assertTrue(SettingsStore.vkPoolOf(prefs, 2).isEmpty())
    }
}
