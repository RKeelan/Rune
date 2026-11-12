package com.rkeelan.rune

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
