package com.csqtt.client

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val TOKEN = "vk1.a." + "Ab3_-".repeat(10)

/** M-82 / D30: a permanent token is taken, an expiring one asked again once and then refused, on both sign-in paths. */
class ExpiringTokenRefusedTest {
    @Test fun permanentTakenExpiringRetriedOnceThenRefused() {
        assertEquals(VkTokenDecision.Accept, VkTokenPolicy.decide(expiresIn = 0, retried = false))
        assertEquals(VkTokenDecision.Accept, VkTokenPolicy.decide(expiresIn = 0, retried = true))
        assertEquals(VkTokenDecision.Retry, VkTokenPolicy.decide(expiresIn = 86_400, retried = false))
        assertEquals(VkTokenDecision.RefuseExpiring, VkTokenPolicy.decide(expiresIn = 86_400, retried = true))
    }
}

/** M-82: the parser behind P3's paste field. */
class PastedTokenParseTest {
    @Test fun aBareTokenOrTheSignInsAddressIsRead() {
        assertEquals(VkTokenInput(TOKEN, "", 0), VkTokenParse.parse("  $TOKEN \n"))
        val url = "https://oauth.vk.com/blank.html#access_token=$TOKEN&expires_in=0&user_id=12345"
        assertEquals(VkTokenInput(TOKEN, "12345", 0), VkTokenParse.parse(url))
        val expiring = "https://oauth.vk.ru/blank.html#access_token=$TOKEN&expires_in=86400&user_id=7"
        assertEquals(86_400L, VkTokenParse.parse(expiring)?.expiresIn)
    }

    @Test fun anythingElseIsRefused() {
        for (text in listOf("", "hello", "vk1.a.short", "$TOKEN extra", "https://oauth.vk.com/blank.html#error=access_denied",
            "https://oauth.vk.com/blank.html#access_token=not-a-token&user_id=1")) {
            assertNull(text, VkTokenParse.parse(text))
        }
    }
}

/** M-79: accounts archived by user id; a removal drops only that account; a non-numeric id is never archived. */
class VkAccountArchiveTest {
    @Test fun accountsAreKeptByUserIdAndRemovedOneByOne() {
        var json = ""
        json = VkAccounts.put(json, "12345", "enc-a", 0L)
        json = VkAccounts.put(json, "777", "enc-b", 1_800_000_000_000L)
        json = VkAccounts.put(json, "12345", "enc-a2", 0L)   // a new sign-in replaces the account's token
        assertEquals(listOf("12345", "777"), VkAccounts.ids(json))
        assertEquals("enc-a2", org.json.JSONObject(json).getJSONObject("12345").getString("t"))
        json = VkAccounts.remove(json, "777")
        assertEquals(listOf("12345"), VkAccounts.ids(json))
        assertEquals(json, VkAccounts.put(json, "", "x", 0L))
        assertEquals(json, VkAccounts.put(json, "id12", "x", 0L))
        assertEquals(emptyList<String>(), VkAccounts.ids("not json"))
    }

    // P3 B3, «Аккаунты VK»: a profile takes an archived account without a new sign-in
    private val archive = stringPreferencesKey("vk_accounts_v1")
    private fun enc(value: String) = "enc($value)"
    private fun dec(value: String?) = value?.removePrefix("enc(")?.removeSuffix(")")

    private fun archived(): androidx.datastore.preferences.core.MutablePreferences = mutablePreferencesOf().also { prefs ->
        prefs[archive] = VkAccounts.put(VkAccounts.put("", "12345", enc("token-a"), 0L), "777", enc("token-b"), 0L)
    }

    @Test fun aProfileTakesAnArchivedAccountsTokenAndItsId() {
        val prefs = archived()
        assertTrue(SettingsStore.selectVkAccountKeys(prefs, 4, "777", ::enc, ::dec))
        assertEquals(enc("token-b"), prefs[stringPreferencesKey("vk_access_token_encrypted_4")])
        assertEquals("777", prefs[stringPreferencesKey("vk_access_token_user_id_4")])
        assertNull("another profile is not touched", prefs[stringPreferencesKey("vk_access_token_encrypted")])
        assertEquals("the archive is as it was", listOf("12345", "777"), VkAccounts.ids(prefs[archive]!!))
    }

    @Test fun anAccountThatIsNotThereOrCannotBeReadChangesNothing() {
        val prefs = archived()
        val before = prefs.asMap()
        assertFalse(SettingsStore.selectVkAccountKeys(prefs, 4, "999", ::enc, ::dec))
        assertFalse("the keystore lost its key", SettingsStore.selectVkAccountKeys(prefs, 4, "777", ::enc) { null })
        assertFalse(SettingsStore.selectVkAccountKeys(prefs, 4, "777", ::enc) { error("keystore") })
        assertEquals(before, prefs.asMap())
    }
}

/**
 * Card p3-vk-refusal-codes (the operator, 2026-11-28: «Every profile»): «Удалить» takes the account from the phone — the
 * list and every profile that holds it — so that «Аккаунт VK удалён с этого телефона» is so. An account is its id and
 * its token: a profile is found by either.
 */
class DeletedAccountTest {
    private val archive = stringPreferencesKey("vk_accounts_v1")
    private fun enc(value: String) = "enc($value)"
    private fun dec(value: String?) = value?.removePrefix("enc(")?.removeSuffix(")")
    private fun held(profile: Int) = stringPreferencesKey("vk_access_token_encrypted_$profile")
    private fun id(profile: Int) = stringPreferencesKey("vk_access_token_user_id_$profile")

    // two accounts signed in on the phone: 12345 holds token-a, 777 holds token-b
    private fun archived(): androidx.datastore.preferences.core.MutablePreferences = mutablePreferencesOf().also { prefs ->
        prefs[archive] = VkAccounts.put(VkAccounts.put("", "12345", enc("token-a"), 0L), "777", enc("token-b"), 0L)
    }

    @Test fun aDeletedAccountLeavesTheListAndEveryProfileThatIsOnIt() {
        val prefs = archived()
        SettingsStore.selectVkAccountKeys(prefs, 4, "777", ::enc, ::dec)
        SettingsStore.selectVkAccountKeys(prefs, 5, "777", ::enc, ::dec)
        SettingsStore.selectVkAccountKeys(prefs, 6, "12345", ::enc, ::dec)
        SettingsStore.selectVkAccountKeys(prefs, CsqttConstants.Profiles.MAX_INDEX, "777", ::enc, ::dec)
        // the first profile, the one most users are on: its keys carry no number
        SettingsStore.selectVkAccountKeys(prefs, CsqttConstants.Profiles.MIN_INDEX, "777", ::enc, ::dec)
        val firstHeld = stringPreferencesKey("vk_access_token_encrypted")
        val firstId = stringPreferencesKey("vk_access_token_user_id")
        assertEquals(enc("token-b"), prefs[firstHeld])

        SettingsStore.removeVkAccountKeys(prefs, "777", "", ::dec)
        assertEquals(listOf("12345"), VkAccounts.ids(prefs[archive]!!))
        for (profile in listOf(4, 5, CsqttConstants.Profiles.MAX_INDEX)) {
            assertNull("profile $profile", prefs[held(profile)])
            assertNull("profile $profile", prefs[id(profile)])
        }
        assertNull("the first profile", prefs[firstHeld])
        assertNull("the first profile", prefs[firstId])
        assertEquals("a profile on another account keeps it", enc("token-a"), prefs[held(6)])
        assertEquals("12345", prefs[id(6)])
    }

    @Test fun aProfileOnAnOlderTokenOfTheAccountLosesItToo() {
        // 777 was signed in to again elsewhere: the list holds its newer token, profile 4 the older one, under its id —
        // and so does the first profile, whose keys carry no number: found by the id alone
        val prefs = archived()
        prefs[held(4)] = enc("token-old")
        prefs[id(4)] = "777"
        prefs[stringPreferencesKey("vk_access_token_encrypted")] = enc("token-older")
        prefs[stringPreferencesKey("vk_access_token_user_id")] = "777"
        SettingsStore.removeVkAccountKeys(prefs, "777", "", ::dec)
        assertNull(prefs[held(4)])
        assertNull(prefs[id(4)])
        assertNull("the first profile, by its id", prefs[stringPreferencesKey("vk_access_token_encrypted")])
        assertNull(prefs[stringPreferencesKey("vk_access_token_user_id")])
    }

    @Test fun aProfileThatHoldsTheAccountsTokenUnderNoIdLosesItToo() {
        // the same token pasted by hand names no account: found by the token, encrypted or stored before encryption
        val prefs = archived()
        prefs[held(4)] = enc("token-b")
        prefs[stringPreferencesKey("vk_access_token_5")] = "token-b"
        prefs[held(6)] = enc("token-c")   // another pasted token: not this account's
        prefs[stringPreferencesKey("vk_access_token_encrypted")] = enc("token-b")   // the first profile, by the token alone
        SettingsStore.removeVkAccountKeys(prefs, "777", "", ::dec)
        assertNull(prefs[held(4)])
        assertNull(prefs[stringPreferencesKey("vk_access_token_5")])
        assertEquals(enc("token-c"), prefs[held(6)])
        assertNull("the first profile, by the token", prefs[stringPreferencesKey("vk_access_token_encrypted")])
    }

    @Test fun theRowOfATokenWithNoListedAccountGoesFromEveryProfileThatHoldsThatToken() {
        // profile 4's token was pasted by hand, and profile 5 had the same one pasted; the list never held it
        val prefs = archived()
        prefs[held(4)] = enc("token-c")
        prefs[held(5)] = enc("token-c")
        SettingsStore.selectVkAccountKeys(prefs, 6, "777", ::enc, ::dec)
        prefs[held(7)] = enc("token-d")   // another token pasted by hand: it names no id either, and is not this one
        SettingsStore.clearVkAccessTokenKeys(prefs, 4, ::dec)
        assertNull(prefs[held(4)])
        assertNull(prefs[held(5)])
        assertEquals(enc("token-b"), prefs[held(6)])
        assertEquals(enc("token-d"), prefs[held(7)])
        assertEquals("the list is as it was", listOf("12345", "777"), VkAccounts.ids(prefs[archive]!!))
    }

    @Test fun aTokenWhoseAccountLeftTheListStillNamesItsIdAndGoesByBoth() {
        // 900 left the list when VK refused a token of it; profiles 4 and 5 still name it, each on a token of its own
        val prefs = archived()
        prefs[held(4)] = enc("token-x")
        prefs[id(4)] = "900"
        prefs[held(5)] = enc("token-y")
        prefs[id(5)] = "900"
        SettingsStore.clearVkAccessTokenKeys(prefs, 4, ::dec)
        for (profile in listOf(4, 5)) {
            assertNull("profile $profile", prefs[held(profile)])
            assertNull("profile $profile", prefs[id(profile)])
        }
        assertEquals(listOf("12345", "777"), VkAccounts.ids(prefs[archive]!!))
    }

    @Test fun aPastedTokenThatIsAListedAccountsTakesThatAccountFromTheListToo() {
        // the token the list holds for 777, pasted by hand into profile 4: deleted there, no copy of it stays on the phone
        val prefs = archived()
        prefs[held(4)] = enc("token-b")
        SettingsStore.selectVkAccountKeys(prefs, 5, "777", ::enc, ::dec)
        SettingsStore.clearVkAccessTokenKeys(prefs, 4, ::dec)
        assertEquals(listOf("12345"), VkAccounts.ids(prefs[archive]!!))
        assertNull(prefs[held(4)])
        assertNull(prefs[held(5)])
        assertNull(prefs[id(5)])
    }

    @Test fun aTokenThatCannotBeReadIsFoundByNothingAndItsOwnProfileIsClearedAllTheSame() {
        val prefs = archived()
        prefs[held(4)] = enc("token-c")
        prefs[held(5)] = enc("token-c")
        SettingsStore.clearVkAccessTokenKeys(prefs, 4) { error("keystore") }
        assertNull(prefs[held(4)])
        assertEquals("nothing says profile 5 holds the same", enc("token-c"), prefs[held(5)])
        // a listed account whose entry cannot be read is found by its id alone
        SettingsStore.selectVkAccountKeys(prefs, 6, "777", ::enc, ::dec)
        prefs[held(7)] = enc("token-b")
        SettingsStore.removeVkAccountKeys(prefs, "777", "") { null }
        assertEquals(listOf("12345"), VkAccounts.ids(prefs[archive]!!))
        assertNull(prefs[held(6)])
        assertEquals("under no id, and its token unread, it is not the one", enc("token-b"), prefs[held(7)])
    }

    @Test fun nothingNamedTakesNothing() {
        val prefs = archived()
        SettingsStore.selectVkAccountKeys(prefs, 4, "777", ::enc, ::dec)
        prefs[held(5)] = enc("token-c")
        val before = prefs.asMap()
        SettingsStore.removeVkAccountKeys(prefs, "", "", ::dec)
        SettingsStore.removeVkAccountKeys(prefs, " ", "  ", ::dec)
        assertEquals(before, prefs.asMap())
        // an account that is not there: the list and the profiles keep what they have
        SettingsStore.removeVkAccountKeys(prefs, "999", "", ::dec)
        assertEquals(listOf("12345", "777"), VkAccounts.ids(prefs[archive]!!))
        assertEquals(enc("token-b"), prefs[held(4)])
        assertEquals("777", prefs[id(4)])
        assertEquals(enc("token-c"), prefs[held(5)])
    }
}

/**
 * Card p3-vk-run-account: a token VK refused is cleared where it is still held, and nowhere else. A running tunnel makes
 * its calls with the account it started with, so its profile may hold another account by the time VK refuses the run's.
 */
class RefusedTokenTest {
    private val archive = stringPreferencesKey("vk_accounts_v1")
    private fun enc(value: String) = "enc($value)"
    private fun dec(value: String?) = value?.removePrefix("enc(")?.removeSuffix(")")
    private fun held(profile: Int) = stringPreferencesKey("vk_access_token_encrypted_$profile")
    private fun id(profile: Int) = stringPreferencesKey("vk_access_token_user_id_$profile")

    // two accounts signed in on the phone: 12345 holds token-a, 777 holds token-b
    private fun archived(): androidx.datastore.preferences.core.MutablePreferences = mutablePreferencesOf().also { prefs ->
        prefs[archive] = VkAccounts.put(VkAccounts.put("", "12345", enc("token-a"), 0L), "777", enc("token-b"), 0L)
    }

    @Test fun theProfileThatStillHoldsTheRefusedTokenLosesItAndTheAccountLeavesTheArchive() {
        val prefs = archived()
        SettingsStore.selectVkAccountKeys(prefs, 4, "777", ::enc, ::dec)
        SettingsStore.dropRefusedVkTokenKeys(prefs, 4, "token-b", ::dec)
        assertNull(prefs[held(4)])
        assertNull(prefs[id(4)])
        assertEquals("the other account is as it was", listOf("12345"), VkAccounts.ids(prefs[archive]!!))
    }

    @Test fun anAccountPickedUnderTheTunnelStaysWhenVkRefusesTheOneTheTunnelRanOn() {
        // the run started on 777; with the tunnel on the user picked 12345 for the next connection
        val prefs = archived()
        SettingsStore.selectVkAccountKeys(prefs, 4, "12345", ::enc, ::dec)
        SettingsStore.dropRefusedVkTokenKeys(prefs, 4, "token-b", ::dec)
        assertEquals("the profile keeps the account it holds by now", enc("token-a"), prefs[held(4)])
        assertEquals("12345", prefs[id(4)])
        assertEquals("the refused account is not offered again, the stored one is", listOf("12345"), VkAccounts.ids(prefs[archive]!!))
    }

    @Test fun aPastedTokenWithNoAccountGoesFromItsProfileAlone() {
        val prefs = archived()
        prefs[held(4)] = enc("token-c")
        val before = prefs[archive]
        SettingsStore.dropRefusedVkTokenKeys(prefs, 4, "token-c", ::dec)
        assertNull(prefs[held(4)])
        assertEquals(before, prefs[archive])
    }

    @Test fun aTokenStoredBeforeEncryptionIsTheRefusedOneToo() {
        val prefs = archived()
        prefs[stringPreferencesKey("vk_access_token_4")] = "token-b"
        prefs[id(4)] = "777"
        SettingsStore.dropRefusedVkTokenKeys(prefs, 4, "token-b", ::dec)
        assertNull(prefs[stringPreferencesKey("vk_access_token_4")])
        assertNull(prefs[id(4)])
        assertEquals(listOf("12345"), VkAccounts.ids(prefs[archive]!!))
    }

    @Test fun aProfileOnAnOlderTokenLosesItAndTheAccountsNewerTokenStaysInTheArchive() {
        // account 777 was signed in to again from another profile: the archive holds its newer token, this profile the
        // older one. VK refuses the older: it goes from the profile, and the account is still offered with its newer one
        val prefs = archived()
        prefs[held(4)] = enc("token-old")
        prefs[id(4)] = "777"
        SettingsStore.dropRefusedVkTokenKeys(prefs, 4, "token-old", ::dec)
        assertNull(prefs[held(4)])
        assertNull(prefs[id(4)])
        assertEquals(listOf("12345", "777"), VkAccounts.ids(prefs[archive]!!))
        assertEquals(enc("token-b"), VkAccounts.encryptedToken(prefs[archive]!!, "777"))
    }

    @Test fun anotherProfileOnTheSameAccountKeepsTheTokenItHolds() {
        val prefs = archived()
        SettingsStore.selectVkAccountKeys(prefs, 4, "777", ::enc, ::dec)
        SettingsStore.selectVkAccountKeys(prefs, 5, "777", ::enc, ::dec)
        SettingsStore.dropRefusedVkTokenKeys(prefs, 4, "token-b", ::dec)
        assertEquals(enc("token-b"), prefs[held(5)])
        assertEquals("777", prefs[id(5)])
    }

    @Test fun whatIsNotTheRefusedTokenIsNotTouched() {
        val prefs = archived()
        SettingsStore.selectVkAccountKeys(prefs, 4, "777", ::enc, ::dec)
        val before = prefs.asMap()
        SettingsStore.dropRefusedVkTokenKeys(prefs, 4, "token-z", ::dec)
        SettingsStore.dropRefusedVkTokenKeys(prefs, 4, "", ::dec)
        SettingsStore.dropRefusedVkTokenKeys(prefs, 4, "  ", ::dec)
        // an entry the keystore cannot read is not the refused one, whether it answers nothing or fails
        SettingsStore.dropRefusedVkTokenKeys(prefs, 4, "token-b") { null }
        SettingsStore.dropRefusedVkTokenKeys(prefs, 4, "token-b") { error("keystore") }
        // no token is no refused token: a profile that holds none keeps what it has
        prefs[id(6)] = "777"
        val withSix = prefs.asMap()
        SettingsStore.dropRefusedVkTokenKeys(prefs, 6, "", ::dec)
        assertEquals(withSix, prefs.asMap())
        prefs.remove(id(6))
        assertEquals(before, prefs.asMap())
    }

    @Test fun theArchiveLosesOnlyTheAccountsThatHoldTheNamedToken() {
        var json = VkAccounts.put(VkAccounts.put("", "12345", "enc-a", 0L), "777", "enc-b", 0L)
        json = VkAccounts.put(json, "900", "enc-b", 0L)   // the same token under two ids
        assertEquals(listOf("12345"), VkAccounts.ids(VkAccounts.removeHolding(json) { it == "enc-b" }))
        assertEquals("nothing named: the stored text itself comes back", json, VkAccounts.removeHolding(json) { false })
        assertEquals("not json", VkAccounts.removeHolding("not json") { true })
    }
}
