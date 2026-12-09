package com.csqtt.client

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The run reads its own profile (the operator, 2026-11-21): while the tunnel runs on one profile and another is open in
 * the screens, a run-scoped store reads and writes the run's routing and VPN settings, and an edit in the open profile
 * never reaches them — through the real DataStore.
 */
@RunWith(AndroidJUnit4::class)
class RunScopedStoreTest {
    @Test
    fun theRunsSettingsAreItsOwnWhileAnotherProfileIsOpen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val screens = SettingsStore(context)
        val run = SettingsStore(context, ProfileScope.Run)
        val runSlot = 15
        val openSlot = 14
        try {
            screens.clearProfile(runSlot)
            screens.clearProfile(openSlot)
            screens.pickConnection(runSlot)
            screens.saveTemplateDomainsEnabled(false)
            screens.saveAppRoutingAll(true)
            run.saveRunProfile(runSlot)

            // «Добавить профиль» while connected: another profile is open, with settings of its own
            screens.pickConnection(openSlot)
            screens.saveTemplateDomainsEnabled(true)
            screens.saveAppRoutingAll(false)

            assertFalse("the run keeps its RU list off", run.routingSnapshot.first().templateDomainsEnabled)
            assertTrue("the run keeps its app routing", run.vpnSettings.first().allApps)
            assertEquals(runSlot, run.selectedProfileIndex.first())
            assertTrue(screens.routingSnapshot.first().templateDomainsEnabled)
            assertEquals(openSlot, screens.selectedProfileIndex.first())

            // a run-scoped write lands on the run's profile, not the open one
            run.saveTemplateDomainsEnabled(true)
            assertTrue(run.routingSnapshot.first().templateDomainsEnabled)
            screens.pickConnection(runSlot)
            assertTrue(screens.routingSnapshot.first().templateDomainsEnabled)

            // no run: a run-scoped store follows the active profile
            run.clearRunProfile()
            screens.pickConnection(openSlot)
            assertEquals(openSlot, run.selectedProfileIndex.first())
        } finally {
            run.clearRunProfile()
            screens.clearProfile(runSlot)
            screens.clearProfile(openSlot)
        }
    }
}
