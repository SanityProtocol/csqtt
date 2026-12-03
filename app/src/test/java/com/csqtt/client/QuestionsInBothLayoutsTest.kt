package com.csqtt.client

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whatever Home tells or asks is in both of its layouts (P3-PLAN §1.3a: a layout never hides a question). The notices are
 * one list, made here; each layout draws it by a `when` over the sealed kinds with no `else`, so a kind one of them does
 * not draw does not compile.
 */
class QuestionsInBothLayoutsTest {
    private fun notices(
        state: ConnectionState,
        notifications: Boolean = true,
        wifi: WifiStatus? = null,
        linkMissing: Boolean = false,
        subscription: SubscriptionMeta? = null,
        handOver: HandOverResult? = null,
        accounts: List<VkAccounts.Entry> = emptyList(),
        accountSelected: Boolean = false,
        refusedKey: String = "",
        questions: List<Question> = emptyList(),
    ) = homeNotices(state, notifications, wifi, linkMissing, subscription, handOver, accounts, accountSelected, refusedKey, questions)

    @Test
    fun aQuestionOfServerIsToldOnHomeWhileItStands() {
        // K0 (P3 B4a): a checked VPS's choice is seen from «Главная», whatever the tunnel does; another tab's question
        // is not «Сервер»'s to tell
        val choice = Question("deploy:3", QuestionPlace.Server, "Проверка «Хельсинки» готова", "Нашлось 2 сервера CSQTT. Что с ними сделать?", "Выбрать")
        val asked = listOf(choice, Question("captcha", QuestionPlace.Home, "Нужна капча"))
        val told = HomeNotice.ServerQuestion("Проверка «Хельсинки» готова", "Нашлось 2 сервера CSQTT. Что с ними сделать?", "Выбрать", vps = 3)
        assertEquals(listOf(told), notices(ConnectionState.Idle, questions = asked))
        assertEquals(listOf(told), notices(ConnectionState.Connected(10), questions = asked))
        assertEquals(emptyList<HomeNotice>(), notices(ConnectionState.Idle, questions = asked.drop(1)))
        assertEquals(3, DeployOwner.vpsOf(choice))
        assertEquals(null, DeployOwner.vpsOf(asked[1]))
    }

    @Test
    fun aWorkingTunnelWithNothingToSayHasNoNotice() {
        assertEquals(emptyList<HomeNotice>(), notices(ConnectionState.Connected(10)))
        assertEquals(emptyList<HomeNotice>(), notices(ConnectionState.Idle))
    }

    @Test
    fun aStopTheUserDidNotAskForSaysItsCauseAndTheWayOut() {
        assertEquals(
            listOf(HomeNotice.Stopped(StopCause.VK_SIGN_IN_AGAIN, vkSignIn = true, appSettings = false)),
            notices(ConnectionState.Failed(StopCause.VK_SIGN_IN_AGAIN)),
        )
        for (cause in listOf(StopCause.SYSTEM_KILLED, StopCause.STOPPED_OUTSIDE)) {
            assertEquals(listOf(HomeNotice.Stopped(cause, vkSignIn = false, appSettings = true)), notices(ConnectionState.Failed(cause)))
        }
        assertEquals(
            listOf(HomeNotice.Stopped(StopCause.DEVICE_LIMIT, vkSignIn = false, appSettings = false)),
            notices(ConnectionState.Failed(StopCause.DEVICE_LIMIT)),
        )
        // card p3-vk-refusal-codes: an account VK asks to confirm is confirmed at VK, and a new sign-in would not
        // help. A page VK has blocked stops the run as a dead token does (the test below); the cause a build before
        // that stored for it reads as it was, with no sign-in under it
        val blockedBefore = "Аккаунт VK удалён или заблокирован: войдите в другой аккаунт"
        assertEquals(
            listOf(HomeNotice.Stopped(blockedBefore, vkSignIn = false, appSettings = false)),
            notices(ConnectionState.Failed(blockedBefore)),
        )
        assertEquals(
            listOf(HomeNotice.Stopped(StopCause.VK_CONFIRM_ACCOUNT, vkSignIn = false, appSettings = false)),
            notices(ConnectionState.Failed(StopCause.VK_CONFIRM_ACCOUNT)),
        )
    }

    @Test
    fun aStopForARefusedAccountLeadsToTheListAndNamesTheAccount() {
        // card p3-vk-phone-account: VK refused the selected account — it stays on the phone, marked, and the way out is
        // the list, where another is picked; the account the stop was for — the one the refusal unselected, by its
        // key — is the one named
        val refused = VkAccounts.Entry("777", 2_000L)
        val earlier = VkAccounts.Entry("555", 1_000L)
        val accounts = listOf(VkAccounts.Entry("12345", 0L), earlier, refused)
        val bare = HomeNotice.Stopped(StopCause.VK_ACCOUNT_REFUSED, vkSignIn = false, appSettings = false, vkChoose = true)
        assertEquals(
            listOf(bare.copy(refused = refused)),
            notices(ConnectionState.Failed(StopCause.VK_ACCOUNT_REFUSED), accounts = accounts, refusedKey = "777"),
        )
        // by the key, not by the latest mark: the stop was for the one marked earlier
        assertEquals(
            listOf(bare.copy(refused = earlier)),
            notices(ConnectionState.Failed(StopCause.VK_ACCOUNT_REFUSED), accounts = accounts, refusedKey = "555"),
        )
        // the account was deleted since: the cause and the way out are still said, and no account is named — never
        // another one, which VK had refused earlier (the verify's N1 of p3-vk-phone-account)
        assertEquals(
            listOf(bare),
            notices(ConnectionState.Failed(StopCause.VK_ACCOUNT_REFUSED), accounts = accounts - refused, refusedKey = "777"),
        )
        // no key (a store from before the key was kept), or the key's account no longer marked: none is named
        assertEquals(listOf(bare), notices(ConnectionState.Failed(StopCause.VK_ACCOUNT_REFUSED), accounts = accounts))
        assertEquals(
            listOf(bare),
            notices(ConnectionState.Failed(StopCause.VK_ACCOUNT_REFUSED), accounts = accounts, refusedKey = "12345"),
        )
        // an account selected since — another, or the refused one picked again, which clears its mark: the stop's
        // account is no longer what to act on, so none is named (the review's F5)
        assertEquals(
            listOf(bare),
            notices(ConnectionState.Failed(StopCause.VK_ACCOUNT_REFUSED), accounts = accounts, accountSelected = true, refusedKey = "777"),
        )
        // accounts on the phone and none selected, VK not asked (a start from the tile; the review's F3): the list is
        // the way out, and no account is named — none was refused by this stop
        assertEquals(
            listOf(HomeNotice.Stopped(StopCause.VK_CHOOSE_ACCOUNT, vkSignIn = false, appSettings = false, vkChoose = true)),
            notices(ConnectionState.Failed(StopCause.VK_CHOOSE_ACCOUNT), accounts = accounts, refusedKey = "777"),
        )
        // any other stop names no account, whatever the list holds
        assertEquals(
            listOf(HomeNotice.Stopped(StopCause.VK_SIGN_IN_AGAIN, vkSignIn = true, appSettings = false)),
            notices(ConnectionState.Failed(StopCause.VK_SIGN_IN_AGAIN), accounts = accounts, refusedKey = "777"),
        )
    }

    @Test
    fun theCaptchaAndTheNotificationsLine() {
        assertEquals(listOf(HomeNotice.Captcha), notices(ConnectionState.CaptchaNeeded))
        // without notifications the captcha prompt cannot show: said whatever the state is
        assertEquals(listOf(HomeNotice.NotificationsOff), notices(ConnectionState.Idle, notifications = false))
        assertEquals(
            listOf(HomeNotice.NotificationsOff, HomeNotice.Captcha),
            notices(ConnectionState.CaptchaNeeded, notifications = false),
        )
    }

    @Test
    fun theWifiQuestions() {
        val rule = WifiRule.ONLY_CHECKED
        assertEquals(
            listOf(HomeNotice.PausedOn("Дом")),
            notices(ConnectionState.PausedOnWifi, wifi = WifiStatus(rule, name = "Дом")),
        )
        // the network's name is said for a pause only
        assertEquals(emptyList<HomeNotice>(), notices(ConnectionState.Connected(3), wifi = WifiStatus(rule, name = "Дом")))
        assertEquals(
            listOf(HomeNotice.WifiNameUnknown),
            notices(ConnectionState.Connected(3), wifi = WifiStatus(rule, nameUnknown = true)),
        )
        assertEquals(
            listOf(HomeNotice.WifiOffer("Office", rule)),
            notices(ConnectionState.Connected(3), wifi = WifiStatus(rule, name = "Office", offer = "Office")),
        )
    }

    @Test
    fun aProfileThatWaitsForItsLinkSaysSoWhileNothingRuns() {
        assertEquals(listOf(HomeNotice.NeedLink), notices(ConnectionState.Idle, linkMissing = true))
        assertEquals(listOf(HomeNotice.NeedLink, HomeNotice.Stopped("x", vkSignIn = false, appSettings = false)).toSet(),
            notices(ConnectionState.Failed("x"), linkMissing = true).toSet())
        // a run on another profile is not this profile's missing link
        assertEquals(listOf<HomeNotice>(), notices(ConnectionState.Connected(3), linkMissing = true))
        assertEquals(listOf<HomeNotice>(), notices(ConnectionState.Stopping, linkMissing = true))
        assertEquals(listOf<HomeNotice>(), notices(ConnectionState.Idle))
    }

    @Test
    fun theOutcomesOfBackgroundWork() {
        val failed = SubscriptionMeta(title = "Мой VPN", lastError = "Сертификат сервера подписки изменился")
        val skipped = SubscriptionMeta(title = "Мой VPN", lastSkipped = "2 узла пропущены")
        val said = notices(ConnectionState.Idle, subscription = failed).single() as HomeNotice.Outcome
        assertTrue(said.bad)
        assertTrue("Мой VPN" in said.text)
        // a failure that is not about the certificate leads nowhere; one that kept the certificate it was shown leads to
        // the question about it
        assertEquals(null, said.certOf)
        val refused = failed.copy(url = "https://sub.example.net/c/1", refusedSha256 = "ab".repeat(32))
        assertEquals("https://sub.example.net/c/1", (notices(ConnectionState.Idle, subscription = refused).single() as HomeNotice.Outcome).certOf)
        val warned = notices(ConnectionState.Idle, subscription = skipped).single() as HomeNotice.Outcome
        assertFalse(warned.bad)
        assertTrue(warned.warn)
        // a refresh that went well says nothing
        assertEquals(emptyList<HomeNotice>(), notices(ConnectionState.Idle, subscription = SubscriptionMeta(title = "Мой VPN")))
        val handed = notices(ConnectionState.Idle, handOver = HandOverResult(ok = true, text = "Хеши переданы серверу", at = 0L)).single() as HomeNotice.Outcome
        assertFalse(handed.bad || handed.warn)
        assertTrue((notices(ConnectionState.Idle, handOver = HandOverResult(false, "Сервер не принял хеши", 0L)).single() as HomeNotice.Outcome).bad)
    }

    @Test
    fun eachLayoutDrawsEveryKindByAnExhaustiveWhen() {
        val kinds = listOf("NotificationsOff", "Stopped", "Captcha", "PausedOn", "PausedFor", "WifiNameUnknown", "WifiOffer", "NeedLink", "Outcome", "ServerQuestion")
        // the kinds this test knows are the kinds there are
        val declared = Regex("""(?:data object|data class) (\w+)""").findAll(
            source("HomeNotices.kt", ui = false).substringAfter("sealed interface HomeNotice").substringBefore("\ninternal fun homeNotices"),
        ).map { it.groupValues[1] }.toList()
        assertEquals(kinds.sorted(), declared.sorted())
        for (layout in listOf("HomeOne.kt", "HomeList.kt")) {
            val whens = noticeWhens(source(layout, ui = true))
            assertTrue("$layout draws the notices", whens.isNotEmpty())
            for (branches in whens) {
                assertFalse("$layout: an else would let a new kind go undrawn", branches.any { it.trimStart().startsWith("else") })
                for (kind in kinds) assertTrue("$layout: $kind", branches.any { "HomeNotice.$kind" in it })
            }
        }
    }

    /** Each `when (notice) {` of [text]: the lines of its own branches, those one step in from it. */
    private fun noticeWhens(text: String): List<List<String>> {
        val lines = text.lines()
        fun indent(line: String) = line.length - line.trimStart().length
        return lines.withIndex().filter { it.value.trimEnd().endsWith("when (notice) {") }.map { (start, head) ->
            val depth = indent(head)
            lines.drop(start + 1).takeWhile { !(it.trim() == "}" && indent(it) == depth) }
                .filter { it.isNotBlank() && indent(it) == depth + 4 }
        }
    }

    private fun source(name: String, ui: Boolean): String {
        val path = "src/main/java/com/csqtt/client/" + (if (ui) "ui/home/" else "") + name
        return listOf(File("app/$path"), File(path)).first(File::isFile).readText()
    }
}
