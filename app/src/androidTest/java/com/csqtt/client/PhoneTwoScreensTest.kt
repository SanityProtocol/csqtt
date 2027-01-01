package com.csqtt.client

import android.content.Context
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ShellTestKit.recreateFromSavedStateAlone
import com.csqtt.deploy.plan.Version
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Card p3-phone-2 on the device (the operator's points of 2026-12-15): «Ссылки на звонки» as three tabs over the one list, kept
 * through a recreate (APP-PLAN §4.2 rule 11); the one line under the calls fields; a panel on the server alone and the
 * password's copy icon in «Доступ к панели».
 */
@RunWith(AndroidJUnit4::class)
class PhoneTwoScreensTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 14
        private const val VK = "PhoneTwoVkLink_0123456"
        private const val TEAMS = "https://calls.myteam.mail.ru/join/PhoneTwoTeams0123456"
        private const val TEAMS2 = "https://calls.myteam.mail.ru/join/PhoneTwoTeams6543210"
        private const val HOST = "203.0.113.64"
        private const val ELSEWHERE = "Это ссылка VK Teams — сохранится во вкладке «VK Teams»."
        private const val LOCAL = "Панель открыта только на самом сервере — для вашего прокси или SSH-туннеля."

        /** Our server on the panel's port the profile holds, its panel on 127.0.0.1 alone. */
        private fun localPanel(id: String) = listOf(
            "CSQTT_INV|exe|sha=${id}0000000000000000000000000000000000000000000000000000000000|path=/opt/sanityprotocol/csqtt/$id/current/csqtt-server|" +
                "size=1|label=v2.6.0|caption=1|startup=2.6.0|swg=1|mrtt=0",
            "CSQTT_INV|bin|path=/opt/sanityprotocol/csqtt/$id/current/csqtt-server|sha=${id}0000000000000000000000000000000000000000000000000000000000",
            "CSQTT_INV|unit|id=sanity-csqtt-$id.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=0|file_state=enabled|" +
                "fragment=/etc/systemd/system/sanity-csqtt-$id.service|exec=/opt/sanityprotocol/csqtt/$id/current/csqtt-server|exec_ok=1|" +
                "flags=--listen 0.0.0.0:46000 --web-port 46002 --web-bind 127.0.0.1 --config-dir /var/lib/sanityprotocol/csqtt/$id --instance sqc-$id --iface sqc2 --instance-slot 2|" +
                "pre=|pre_status=|env=",
            "CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/$id|files=csqtt.db,env,manifest.json|lock=none|schema=table:client_groups|" +
                "env_keys=CSQTT_WEB_PASS|public_ip=|domain=",
        )
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val slot by lazy { SettingsStore(context, ProfileScope.Fixed(SLOT)) }
    private val deploy get() = (context.applicationContext as CsqttApplication).owners.deploy
    private var vps = -1

    @After
    fun restore() = runBlocking<Unit> {
        deploy.checker = EngineChecker
        deploy.picked.value = null
        if (vps >= 0) store.deleteVps(vps, withProfiles = true)
        store.deleteProfile(SLOT)
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    private fun openTunnel(wait: String) {
        compose.waitUntil(10_000) { shown("Туннель") }
        compose.onNodeWithText("Туннель").performClick()
        compose.waitUntil(10_000) { shown(wait, substring = true) }
    }

    @Test
    fun theLinksSheetIsThreeTabsOverTheOneListAndATypedLinkOutlivesARecreate() {
        runBlocking {
            store.clearProfile(SLOT)
            store.pickConnection(SLOT)
            slot.saveCsqttLinkMode(false)
            slot.saveVkAccess(VkAccess.Hashes)
            slot.saveVkHashesOnly("$VK,$TEAMS")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openTunnel("Ссылки на звонки · 2")
            // opened and closed with nothing changed: the list stays as it is stored, VK first — a running tunnel would ask
            // for «Переподключить» over nothing (the card review's F1)
            compose.onNodeWithText("Ссылки на звонки · 2").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Звонки VK Teams (calls.myteam.mail.ru/join/…)", substring = true) }
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(5_000) { !shown("Звонки VK Teams (calls.myteam.mail.ru/join/…)", substring = true) }
            compose.waitForIdle()
            Thread.sleep(1_000)
            assertEquals("$VK,$TEAMS", runBlocking { slot.vkHashes.first() })
            compose.onNodeWithText("Ссылки на звонки · 2").performScrollTo().performClick()
            // the first tab holding a link: VK Teams, with its own text and no check of the account's
            compose.waitUntil(5_000) { shown("Звонки VK Teams (calls.myteam.mail.ru/join/…)", substring = true) }
            assertTrue(shown("VK Teams 1") && shown("VK 1") && shown("Dion"))
            assertFalse(shown("Проверить актив", substring = true) || shown("Войдите в VK, чтобы проверить"))
            compose.onNode(hasText("VK 1") and isSelectable()).performClick()
            compose.waitUntil(5_000) { shown("Звонки VK (vk.com/call/join/…)", substring = true) }
            assertTrue(shown("Проверить актив", substring = true) || shown("Войдите в VK, чтобы проверить"))
            assertFalse("the wrong text for every kind is gone", shown("Больше ссылок", substring = true))
            // a VK Teams link typed into the VK tab stays where it is typed and says where it goes
            compose.onNode(hasSetTextAction() and hasText("Ссылка 2")).performScrollTo().performTextReplacement(TEAMS2)
            compose.waitUntil(5_000) { shown(ELSEWHERE) }
            assertTrue("not stored while typed", TEAMS2 !in runBlocking { slot.vkHashes.first() })
            // a recreate keeps the tab and the field (rule 11)
            scenario.recreateFromSavedStateAlone()
            compose.waitUntil(10_000) { shown(ELSEWHERE) }
            compose.onNodeWithText("Сохранить").performScrollTo().performClick()
            compose.waitUntil(5_000) { runBlocking { slot.vkHashes.first() }.split(',').toSet() == setOf(TEAMS, TEAMS2, VK) }
            // stored by its host: the VK Teams tab holds two now
            compose.waitUntil(5_000) { shown("Ссылки на звонки · 3") }
            compose.onNodeWithText("Ссылки на звонки · 3").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("VK Teams 2") && shown("VK 1") }
        }
    }

    @Test
    fun theCallsLineSaysWhereACallGoesOneLineAtMost() {
        runBlocking {
            store.clearProfile(SLOT)
            store.pickConnection(SLOT)
            slot.saveCsqttLinkMode(false)
            slot.saveVkAccess(VkAccess.Around)
            slot.saveProvider(Provider.DION)
            slot.saveVkIdentity(VkIdentity.Guest)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel("Авторизация")
            // a guest makes no Dion room: the call goes VK, said in orange beside D48's orange line
            compose.waitUntil(5_000) { shown("Без входа Dion недоступен — звонок через VK.") }
            // the links an own call holds are not used — said once a pick serves as picked
            runBlocking {
                slot.saveVkHashesOnly(VK)
                slot.saveProvider(Provider.VK)
            }
            compose.waitUntil(5_000) { shown("Ссылки на звонки здесь не используются.") }
            assertFalse(shown("Без входа Dion недоступен — звонок через VK."))
            // «По ссылкам», Dion picked with no room: the call goes VK
            runBlocking {
                slot.saveVkIdentity(VkIdentity.Auto)
                slot.saveVkHashesOnly("$TEAMS,$VK")
                slot.saveProvider(Provider.DION)
                slot.saveVkAccess(VkAccess.Hashes)
            }
            compose.waitUntil(5_000) { shown("В ссылках нет Dion — звонок через VK.") }
            assertFalse(shown("Ссылки на звонки здесь не используются."))
        }
    }

    /**
     * R1 (the card review's F10): «Монитор ресурсов»'s rows — «Стек», «Прочее», «Система», «Подкачка» apart now — still add up
     * to the PSS figure over them: the swapped pages moved from Android's «system» to their own row change no sum. (Android's
     * parts add up by its own definitions; what this holds is the split. On a phone with nothing swapped out the split is 0.)
     */
    @Test
    fun theMonitorsRowsAddUpToThePssFigure() {
        val read = MonitorSampler.sample(context)
        val parts = checkNotNull(read.parts)
        val sum = with(parts) { javaKb + nativeKb + graphicsKb + codeKb + stackKb + otherKb + systemKb + swapKb }
        assertEquals(checkNotNull(read.appPssKb), sum)
        assertTrue("a real figure", sum > 0)
    }

    @Test
    fun aPanelOnTheServerAloneIsSaidSoAndThePasswordHasItsCopyIcon() {
        vps = runBlocking { ShellTestKit.aServerFor(store, SLOT, HOST, mainPassword = "MainPass16chars00", webPassword = "WebPass20characters0") }
        runBlocking { store.pickConnection(SLOT) }
        val report = DeployResultSurvivesTest.reportWith(localPanel("loc1"))
        deploy.checker = Checker { _, _, _, _ -> report }
        deploy.picked.value = vps
        val carried = deploy.carried
        deploy.carried = { Version(2, 6, 0) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.waitUntil(15_000) { shown("Сервер") }
                compose.onNodeWithText("Сервер").performClick()
                compose.waitUntil(10_000) { shown("Проверить сервер") }
                compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
                compose.waitUntil(15_000) { shown("CSQTT 2.6.0") }
                assertFalse("no button to a panel that cannot open from here", shown("Панель"))
                compose.onNode(hasContentDescription("Ещё действия")).performScrollTo().performClick()
                compose.waitUntil(5_000) { shown("Доступ к панели") }
                compose.onNodeWithText("Доступ к панели").performClick()
                compose.waitUntil(10_000) { shown(LOCAL) }
                assertTrue(shown("https://127.0.0.1:46002/secret-path-0000/"))
                assertTrue(shown("Копировать адрес"))
                assertFalse("no outside link that cannot open", shown("Открыть панель"))
                // the icon copies what a tap on the password copies, and says so; the sheet and its block outlive a recreate
                compose.onNode(hasContentDescription("Скопировать пароль")).performScrollTo().performClick()
                compose.waitUntil(5_000) { shown("Пароль скопирован") }
                scenario.recreateFromSavedStateAlone()
                compose.waitUntil(10_000) { shown(LOCAL) }
            }
        } finally {
            deploy.carried = carried
        }
    }
}
