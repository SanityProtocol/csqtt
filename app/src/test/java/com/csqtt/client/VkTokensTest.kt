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

    @Test fun aSettingsFilesTokenIsTakenUnderThePastesRule() {
        // the operator, 2026-12-01: «Проверять, как вставку» — a text that is no token is none, and a token that expires (D30)
        assertEquals(VkTokenInput(TOKEN, "", 0), VkTokenParse.permanent(TOKEN))
        assertEquals(VkTokenInput(TOKEN, "12345", 0), VkTokenParse.permanent("https://oauth.vk.com/blank.html#access_token=$TOKEN&expires_in=0&user_id=12345"))
        assertNull(VkTokenParse.permanent("https://oauth.vk.ru/blank.html#access_token=$TOKEN&expires_in=86400&user_id=7"))
        for (text in listOf("", "  ", "hello", "vk1.a.short", "$TOKEN extra")) assertNull(text, VkTokenParse.permanent(text))
    }

    @Test fun anythingElseIsRefused() {
        for (text in listOf("", "hello", "vk1.a.short", "$TOKEN extra", "https://oauth.vk.com/blank.html#error=access_denied",
            "https://oauth.vk.com/blank.html#access_token=not-a-token&user_id=1")) {
            assertNull(text, VkTokenParse.parse(text))
        }
    }
}

/** M-79: the phone's list of VK accounts, by user id; a token that names none has a key of its own. */
class VkAccountListTest {
    private fun dec(value: String?) = value?.removePrefix("enc(")?.removeSuffix(")")

    @Test fun accountsAreKeptByUserIdAndRemovedOneByOne() {
        var json = ""
        json = VkAccounts.put(json, "12345", "enc-a", 0L)
        json = VkAccounts.put(json, "777", "enc-b", 1_800_000_000_000L)
        json = VkAccounts.put(json, "12345", "enc-a2", 0L)   // a new sign-in replaces the account's token
        assertEquals(listOf("12345", "777"), VkAccounts.ids(json))
        assertEquals("enc-a2", org.json.JSONObject(json).getJSONObject("12345").getString("t"))
        json = VkAccounts.remove(json, listOf("777", "not there"))
        assertEquals(listOf("12345"), VkAccounts.ids(json))
        assertEquals("nothing named, nothing rewritten", json, VkAccounts.remove(json, listOf("999")))
        assertEquals(json, VkAccounts.put(json, "", "x", 0L))
        assertEquals(json, VkAccounts.put(json, "id12", "x", 0L))
        assertEquals(emptyList<String>(), VkAccounts.ids("not json"))
        assertNull(VkAccounts.last(""))
        assertEquals("12345", VkAccounts.last(json))
    }

    @Test fun aTokenThatNamesNoAccountHasAKeyOfItsOwnAfterTheAccounts() {
        val key = VkAccounts.tokenKey(TOKEN)
        assertEquals("the same token, the same key", key, VkAccounts.tokenKey(TOKEN))
        assertFalse(key == VkAccounts.tokenKey(TOKEN + "x"))
        assertEquals("never read as a user id", "", VkAccounts.userId(key))
        assertEquals("777", VkAccounts.userId("777"))
        val json = VkAccounts.put(VkAccounts.put("", key, "enc(a)", 0L), "777", "enc(b)", 0L)
        assertEquals(listOf("777", key), VkAccounts.ids(json))
        assertEquals(listOf(VkAccounts.Entry("777", 0L), VkAccounts.Entry(key, 0L)), VkAccounts.entries(json))
        assertEquals("", VkAccounts.entries(json)[1].userId)
    }

    @Test fun aTokenIsReadByItsKeyAndFoundByItsValue() {
        val json = VkAccounts.put(VkAccounts.put("", "12345", "enc(a)", 0L), "777", "enc(b)", 0L)
        assertEquals("b", VkAccounts.token(json, "777", ::dec))
        assertEquals("", VkAccounts.token(json, "999", ::dec))
        assertEquals("the keystore lost its key", "", VkAccounts.token(json, "777") { null })
        assertEquals("", VkAccounts.token(json, "777") { error("keystore") })
        assertEquals(listOf("777"), VkAccounts.holding(json, "b", ::dec))
        assertEquals(emptyList<String>(), VkAccounts.holding(json, "c", ::dec))
        assertEquals("a blank token is nobody's", emptyList<String>(), VkAccounts.holding(json, "", ::dec))
        assertEquals("an entry that cannot be read holds nothing", emptyList<String>(), VkAccounts.holding(json, "b") { null })
    }

    @Test fun aTokenKeptFromBeforeEncryptionIsReadAsItIs() {
        val json = VkAccounts.putPlain("", "42", "old-plain")
        assertEquals("old-plain", VkAccounts.token(json, "42") { null })
        assertEquals(listOf("42"), VkAccounts.holding(json, "old-plain") { null })
    }

    @Test fun aRefusalIsMarkedWithItsTimeAndAChoiceOrANewTokenUnmarksIt() {
        val json = VkAccounts.put(VkAccounts.put("", "12345", "enc(a)", 0L), "777", "enc(b)", 0L)
        val refused = VkAccounts.refused(json, listOf("777", "999"), 1_700_000_000_000L)
        assertEquals(listOf(VkAccounts.Entry("12345", 0L), VkAccounts.Entry("777", 1_700_000_000_000L)), VkAccounts.entries(refused))
        assertEquals("the token stays", "b", VkAccounts.token(refused, "777", ::dec))
        assertEquals("nobody named, nothing rewritten", json, VkAccounts.refused(json, listOf("999"), 1L))
        assertEquals(0L, VkAccounts.entries(VkAccounts.chosen(refused, "777"))[1].refusedAt)
        assertEquals("not marked: nothing rewritten", json, VkAccounts.chosen(json, "777"))
        assertEquals("a new sign-in is a new entry", 0L, VkAccounts.entries(VkAccounts.put(refused, "777", "enc(b2)", 0L))[1].refusedAt)
    }
}

/**
 * Card p3-vk-phone-account (the operator, 2026-12-01: «vk profiles are per phone, not per server or per connection»):
 * the phone has one list of VK accounts and one selected account, which every connection uses. A sign-in or a pasted
 * token adds its account and selects it; a pick selects for the phone; «Удалить» takes the account from the phone.
 */
class PhoneAccountTest {
    private val list = stringPreferencesKey("vk_accounts_v1")
    private val selected = stringPreferencesKey("vk_account_selected")
    private fun enc(value: String) = "enc($value)"
    private fun dec(value: String?) = value?.removePrefix("enc(")?.removeSuffix(")")

    // two accounts on the phone: 12345 holds token-a, 777 holds token-b; 12345 is the selected one
    private fun phone(): androidx.datastore.preferences.core.MutablePreferences = mutablePreferencesOf().also { prefs ->
        prefs[list] = VkAccounts.put(VkAccounts.put("", "12345", enc("token-a"), 0L), "777", enc("token-b"), 0L)
        prefs[selected] = "12345"
    }

    @Test fun aSignInIsInTheListAndIsThePhonesAccount() {
        val prefs = mutablePreferencesOf()
        SettingsStore.saveVkAccountKeys(prefs, "token-a", "12345", 0L, ::enc, ::dec)
        assertEquals("12345", SettingsStore.selectedVkAccount(prefs))
        assertEquals("token-a", VkAccounts.token(prefs[list]!!, "12345", ::dec))
        // a sign-in to another account: both are on the phone, the new one selected
        SettingsStore.saveVkAccountKeys(prefs, "token-b", "777", 0L, ::enc, ::dec)
        assertEquals(listOf("12345", "777"), VkAccounts.ids(prefs[list]!!))
        assertEquals("777", SettingsStore.selectedVkAccount(prefs))
        assertTrue("no profile keeps a token of its own", prefs.asMap().keys.none { it.name.contains("vk_access_token") })
        // nothing to keep: a blank token writes nothing
        val before = HashMap(prefs.asMap())
        SettingsStore.saveVkAccountKeys(prefs, " ", "5", 0L, ::enc, ::dec)
        assertEquals(before, prefs.asMap())
    }

    @Test fun anAccountSaysWhetherASignInMadeIt() {
        // a sign-in's account holds its cookies; a pasted token's none (the row says «через вход» / «через токен»)
        var json = VkAccounts.put("", "12345", "enc-a", 0L, encryptedCookies = "enc-cookies")
        json = VkAccounts.put(json, "777", "enc-b", 0L)
        assertEquals(listOf(true, false), VkAccounts.entries(json).map { it.signedIn })
    }

    @Test fun aTokenPastedWithNoIdIsAnAccountOfTheListToo() {
        val prefs = phone()
        SettingsStore.saveVkAccountKeys(prefs, TOKEN, "", 0L, ::enc, ::dec)
        val key = VkAccounts.tokenKey(TOKEN)
        assertEquals(listOf("12345", "777", key), VkAccounts.ids(prefs[list]!!))
        assertEquals(key, SettingsStore.selectedVkAccount(prefs))
        // a pick of another account does not take it off the phone
        assertTrue(SettingsStore.selectVkAccountKeys(prefs, "777", ::dec))
        assertEquals(TOKEN, VkAccounts.token(prefs[list]!!, key, ::dec))
    }

    @Test fun oneTokenIsOneAccount() {
        // pasted bare, then with the address that names its id: one entry, under the id
        val prefs = mutablePreferencesOf()
        SettingsStore.saveVkAccountKeys(prefs, TOKEN, "", 0L, ::enc, ::dec)
        SettingsStore.saveVkAccountKeys(prefs, TOKEN, "42", 0L, ::enc, ::dec)
        assertEquals(listOf("42"), VkAccounts.ids(prefs[list]!!))
        assertEquals("42", SettingsStore.selectedVkAccount(prefs))
        // the token of a listed account pasted bare is that account, not a second one
        SettingsStore.saveVkAccountKeys(prefs, "token-b", "777", 0L, ::enc, ::dec)
        SettingsStore.saveVkAccountKeys(prefs, TOKEN, "", 0L, ::enc, ::dec)
        assertEquals(listOf("42", "777"), VkAccounts.ids(prefs[list]!!))
        assertEquals("42", SettingsStore.selectedVkAccount(prefs))
    }

    @Test fun aPickSelectsForThePhone() {
        val prefs = phone()
        assertTrue(SettingsStore.selectVkAccountKeys(prefs, "777", ::dec))
        assertEquals("777", SettingsStore.selectedVkAccount(prefs))
        assertEquals("the list is as it was", listOf("12345", "777"), VkAccounts.ids(prefs[list]!!))
    }

    @Test fun anAccountThatIsNotThereOrCannotBeReadChangesNothing() {
        val prefs = phone()
        val before = HashMap(prefs.asMap())
        assertFalse(SettingsStore.selectVkAccountKeys(prefs, "999", ::dec))
        assertFalse("the keystore lost its key", SettingsStore.selectVkAccountKeys(prefs, "777") { null })
        assertFalse(SettingsStore.selectVkAccountKeys(prefs, "777") { error("keystore") })
        assertEquals(before, prefs.asMap())
    }

    @Test fun aSelectionTheListNoLongerHoldsIsNone() {
        val prefs = phone()
        prefs[selected] = "999"
        assertNull(SettingsStore.selectedVkAccount(prefs))
        prefs.remove(list)
        prefs[selected] = "12345"
        assertNull(SettingsStore.selectedVkAccount(prefs))
    }

    @Test fun aDeletedAccountLeavesThePhoneAndTheAppPicksNoOther() {
        val prefs = phone()
        SettingsStore.removeVkAccountKeys(prefs, "12345", ::dec)
        assertEquals(listOf("777"), VkAccounts.ids(prefs[list]!!))
        assertNull("the selected one went: none is selected", SettingsStore.selectedVkAccount(prefs))
        assertNull(prefs[selected])
    }

    @Test fun deletingAnotherAccountLeavesTheSelectionAlone() {
        val prefs = phone()
        SettingsStore.removeVkAccountKeys(prefs, "777", ::dec)
        assertEquals(listOf("12345"), VkAccounts.ids(prefs[list]!!))
        assertEquals("12345", SettingsStore.selectedVkAccount(prefs))
        // one that is not there, or a store with no list: nothing happens
        val before = HashMap(prefs.asMap())
        SettingsStore.removeVkAccountKeys(prefs, "999", ::dec)
        assertEquals(before, prefs.asMap())
        SettingsStore.removeVkAccountKeys(mutablePreferencesOf(), "12345", ::dec)
    }

    @Test fun anEntryThatHoldsTheDeletedAccountsTokenGoesWithIt() {
        // the store's step 13 can leave one token under two keys (it cannot read them): an account is its token too
        val prefs = phone()
        val twin = VkAccounts.tokenKey("stored")
        prefs[list] = VkAccounts.put(prefs[list]!!, twin, enc("token-a"), 0L)
        prefs[selected] = twin
        SettingsStore.removeVkAccountKeys(prefs, "12345", ::dec)
        assertEquals(listOf("777"), VkAccounts.ids(prefs[list]!!))
        assertNull(SettingsStore.selectedVkAccount(prefs))
    }

    @Test fun anAccountThatCannotBeReadIsStillDeletedByItsKey() {
        val prefs = phone()
        SettingsStore.removeVkAccountKeys(prefs, "12345") { null }
        assertEquals(listOf("777"), VkAccounts.ids(prefs[list]!!))
        assertNull(SettingsStore.selectedVkAccount(prefs))
    }
}

/**
 * Card p3-vk-phone-account (the operator, 2026-12-01: «don't delete the account from the phone if rejected by VK. keep
 * it, flag red … ask the user to select a different account»): a token VK calls dead keeps its account in the list,
 * marked with when, and the phone has no selected account after it. A running tunnel makes its calls with the account
 * it started with, so another may be selected by the time VK refuses the run's: that one stays.
 */
class RefusedAccountTest {
    private val list = stringPreferencesKey("vk_accounts_v1")
    private val selected = stringPreferencesKey("vk_account_selected")
    private val refusedKey = stringPreferencesKey("vk_account_refused")
    private fun enc(value: String) = "enc($value)"
    private fun dec(value: String?) = value?.removePrefix("enc(")?.removeSuffix(")")
    private val at = 1_764_621_660_000L

    // two accounts on the phone: 12345 holds token-a, 777 holds token-b; 777 is the selected one
    private fun phone(): androidx.datastore.preferences.core.MutablePreferences = mutablePreferencesOf().also { prefs ->
        prefs[list] = VkAccounts.put(VkAccounts.put("", "12345", enc("token-a"), 0L), "777", enc("token-b"), 0L)
        prefs[selected] = "777"
    }

    @Test fun theRefusedAccountStaysMarkedAndNoneIsSelected() {
        val prefs = phone()
        assertEquals("777", SettingsStore.refuseVkAccountKeys(prefs, "777", at))
        assertEquals(listOf(VkAccounts.Entry("12345", 0L), VkAccounts.Entry("777", at)), VkAccounts.entries(prefs[list]!!))
        assertEquals("its token is kept", "token-b", VkAccounts.token(prefs[list]!!, "777", ::dec))
        assertNull("the app picks no other by itself", SettingsStore.selectedVkAccount(prefs))
        // the account the refusal unselected is the one the stop that follows is for: kept by its key
        assertEquals("777", prefs[refusedKey])
    }

    @Test fun theStopsAccountIsTheOneARefusalUnselectedAndNoOther() {
        // VK refuses 777, the selected one; the user then picks 12345, and VK refuses that too
        val prefs = phone()
        SettingsStore.refuseVkAccountKeys(prefs, "777", at)
        SettingsStore.selectVkAccountKeys(prefs, "12345", ::dec)
        assertEquals("a pick writes nothing of a refusal", "777", prefs[refusedKey])
        SettingsStore.refuseVkAccountKeys(prefs, "12345", at + 60_000L)
        assertEquals("12345", prefs[refusedKey])
        // deleted, the key names an account the list no longer holds: «Главная» then names none, not 777 (N1)
        SettingsStore.removeVkAccountKeys(prefs, "12345", ::dec)
        assertEquals("12345", prefs[refusedKey])
        assertEquals(listOf(VkAccounts.Entry("777", at)), VkAccounts.entries(prefs[list]!!))
        // the key is this phone's, as the list and the selection are: never in a backup
        assertTrue("vk_account_refused" in SettingsStore.notBackedUpGlobalKeys)
    }

    @Test fun theOnlyAccountIsKeptTheSame() {
        val prefs = mutablePreferencesOf()
        SettingsStore.saveVkAccountKeys(prefs, "token-b", "777", 0L, ::enc, ::dec)
        assertEquals("777", SettingsStore.refuseVkAccountKeys(prefs, "777", at))
        assertEquals(listOf(VkAccounts.Entry("777", at)), VkAccounts.entries(prefs[list]!!))
        assertNull(SettingsStore.selectedVkAccount(prefs))
    }

    @Test fun anAccountPickedUnderTheTunnelStaysSelectedWhenVkRefusesTheOneTheTunnelRanOn() {
        val prefs = phone()
        SettingsStore.selectVkAccountKeys(prefs, "12345", ::dec)
        assertEquals("777", SettingsStore.refuseVkAccountKeys(prefs, "777", at))
        assertEquals("12345", SettingsStore.selectedVkAccount(prefs))
        assertEquals(at, VkAccounts.entries(prefs[list]!!).single { it.key == "777" }.refusedAt)
        // nothing was unselected, and no stop follows for it: the run goes on with the picked one
        assertNull(prefs[refusedKey])
    }

    @Test fun aTokenPastedWithNoIdIsKeptAndMarkedToo() {
        val prefs = phone()
        SettingsStore.saveVkAccountKeys(prefs, "token-c", "", 0L, ::enc, ::dec)
        val key = VkAccounts.tokenKey("token-c")
        assertEquals(key, SettingsStore.refuseVkAccountKeys(prefs, key, at))
        assertEquals(at, VkAccounts.entries(prefs[list]!!).single { it.key == key }.refusedAt)
        assertNull(SettingsStore.selectedVkAccount(prefs))
    }

    @Test fun pickedAgainItIsSelectedAndNoLongerMarked() {
        val prefs = phone()
        SettingsStore.refuseVkAccountKeys(prefs, "777", at)
        assertTrue(SettingsStore.selectVkAccountKeys(prefs, "777", ::dec))
        assertEquals("777", SettingsStore.selectedVkAccount(prefs))
        assertEquals(0L, VkAccounts.entries(prefs[list]!!).single { it.key == "777" }.refusedAt)
        // and VK refusing it again marks it again, with the new time
        SettingsStore.refuseVkAccountKeys(prefs, "777", at + 60_000L)
        assertEquals(at + 60_000L, VkAccounts.entries(prefs[list]!!).single { it.key == "777" }.refusedAt)
    }

    @Test fun aNewSignInToItOrItsTokenPastedUnmarksItAndSelectsIt() {
        val signedIn = phone()
        SettingsStore.refuseVkAccountKeys(signedIn, "777", at)
        SettingsStore.saveVkAccountKeys(signedIn, "token-b2", "777", 0L, ::enc, ::dec)
        assertEquals(VkAccounts.Entry("777", 0L), VkAccounts.entries(signedIn[list]!!).single { it.key == "777" })
        assertEquals("777", SettingsStore.selectedVkAccount(signedIn))

        val pasted = phone()
        SettingsStore.refuseVkAccountKeys(pasted, "777", at)
        SettingsStore.saveVkAccountKeys(pasted, "token-b", "", 0L, ::enc, ::dec)
        assertEquals(listOf(VkAccounts.Entry("12345", 0L), VkAccounts.Entry("777", 0L)), VkAccounts.entries(pasted[list]!!))
        assertEquals("777", SettingsStore.selectedVkAccount(pasted))
    }

    @Test fun whatIsNotAnAccountOfTheListIsNotTouched() {
        // a run names its account by key (card p3-vk-account-entry): a key the list does not hold marks nothing
        for (key in listOf("", " ", "999")) {
            val prefs = phone()
            val before = HashMap(prefs.asMap())
            assertNull(key, SettingsStore.refuseVkAccountKeys(prefs, key, at))
            assertEquals(key, before, prefs.asMap())
        }
        assertNull(SettingsStore.refuseVkAccountKeys(mutablePreferencesOf(), "777", at))
    }
}
