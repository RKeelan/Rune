package com.rkeelan.rune

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Asking Play for a newer version, with Play's fake in its place, and what Play's answers lead to. */
@RunWith(RobolectricTestRunner::class)
class AppUpdatesTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun updates(fake: FakeAppUpdateManager, fromPlay: Boolean = true): AppUpdates {
        var updates: AppUpdates? = null
        compose.runOnUiThread { updates = AppUpdates(compose.activity, fake, fromPlay) }
        return updates!!
    }

    private fun check(updates: AppUpdates) {
        compose.runOnUiThread { updates.check() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun fake(): FakeAppUpdateManager = FakeAppUpdateManager(compose.activity)

    @Test
    fun `a newer version is offered, and only a tap starts the update`() {
        val fake = fake().apply { setUpdateAvailable(2, AppUpdateType.IMMEDIATE) }
        val updates = updates(fake)
        check(updates)
        assertNotNull(updates.install)
        assertFalse(fake.isImmediateFlowVisible)
        compose.runOnUiThread { updates.install!!() }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(fake.isImmediateFlowVisible)
    }

    @Test
    fun `nothing is offered without a newer version`() {
        val updates = updates(fake().apply { setUpdateNotAvailable() })
        check(updates)
        assertNull(updates.install)
    }

    @Test
    fun `a copy Play did not install never asks`() {
        val fake = fake().apply { setUpdateAvailable(2, AppUpdateType.IMMEDIATE) }
        val updates = updates(fake, fromPlay = false)
        check(updates)
        assertNull(updates.install)
    }

    private fun checkNow(updates: AppUpdates) {
        compose.runOnUiThread { updates.checkNow() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** The address of the page the activity was last asked to show, or null if it was asked to show none. */
    private fun shownPage(): String? = shadowOf(compose.activity).nextStartedActivity?.data?.toString()

    @Test
    fun `Check for updates starts the update Play offers, and opens no page`() {
        val fake = fake().apply { setUpdateAvailable(2, AppUpdateType.IMMEDIATE) }
        val updates = updates(fake)
        checkNow(updates)
        assertTrue(fake.isImmediateFlowVisible)
        assertNotNull("Home offers it too", updates.install)
        assertNull(shownPage())
    }

    @Test
    fun `Check for updates opens Rune's page in the Play Store when Play has nothing newer`() {
        val fake = fake().apply { setUpdateNotAvailable() }
        checkNow(updates(fake))
        assertFalse(fake.isImmediateFlowVisible)
        assertEquals("market://details?id=com.rkeelan.rune", shownPage())
    }

    @Test
    fun `Check for updates in a copy Play did not install opens the page without asking`() {
        val fake = fake().apply { setUpdateAvailable(2, AppUpdateType.IMMEDIATE) }
        checkNow(updates(fake, fromPlay = false))
        assertFalse(fake.isImmediateFlowVisible)
        assertEquals("market://details?id=com.rkeelan.rune", shownPage())
    }

    @Test
    fun `without the Play Store app, the page opens on Play's website`() {
        shadowOf(compose.activity.application).checkActivities(true)
        // A browser, which opens https addresses but not the Play Store's.
        val browser = ComponentName("browser", "browser.Browser")
        val packages = shadowOf(compose.activity.packageManager)
        packages.addActivityIfNotPresent(browser)
        packages.addIntentFilterForActivity(
            browser,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("https")
            },
        )
        compose.runOnUiThread { openStorePage(compose.activity, PLAY_ID) }
        assertEquals("https://play.google.com/store/apps/details?id=com.rkeelan.rune", shownPage())
    }

    @Test
    fun `Check for updates starts only an update Play offers or has under way, and otherwise opens the store page`() {
        assertEquals(CheckStep.Update, checkStep(UpdateAction.Offer))
        assertEquals(CheckStep.Update, checkStep(UpdateAction.Resume))
        assertEquals(CheckStep.StorePage, checkStep(UpdateAction.None))
        assertEquals("not asked, or asking failed", CheckStep.StorePage, checkStep(null))
    }

    @Test
    fun `a copy installed with adb is not Play's`() {
        assertFalse(installedByPlay(compose.activity))
        shadowOf(compose.activity.packageManager).setInstallSourceInfo(compose.activity.packageName, "com.android.vending", "com.android.vending")
        assertTrue(installedByPlay(compose.activity))
    }

    @Test
    fun `Play's answers become what to do`() {
        assertEquals(UpdateAction.Offer, updateAction(UpdateAvailability.UPDATE_AVAILABLE, immediateAllowed = true))
        assertEquals(UpdateAction.None, updateAction(UpdateAvailability.UPDATE_AVAILABLE, immediateAllowed = false))
        assertEquals(UpdateAction.Resume, updateAction(UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS, immediateAllowed = false))
        assertEquals(UpdateAction.None, updateAction(UpdateAvailability.UPDATE_NOT_AVAILABLE, immediateAllowed = true))
        assertEquals(UpdateAction.None, updateAction(UpdateAvailability.UNKNOWN, immediateAllowed = true))
    }
}
