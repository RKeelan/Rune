package com.rkeelan.rune

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability

/** What Home's Update calls, [AppUpdates.install], or null while there is nothing to update to. */
val LocalInstallUpdate = compositionLocalOf<(() -> Unit)?> { null }

/**
 * Offers the newer version of Rune that Google Play has, through Play's in-app update API, when Play installed this copy. [check]
 * asks Play, and is called each time [activity] starts. While Play has a newer version, [install] starts Play's full-screen update,
 * which downloads and installs it and restarts Rune. An update already under way, as when Rune was killed during one, is resumed as
 * soon as a check finds it.
 *
 * A copy installed any other way, as with adb, and the dev flavour, which Play does not know, never ask Play, and so are never
 * offered an update. Failures are logged and otherwise ignored.
 *
 * Play answers from what the Play Store app last learned, which can lag a release by hours, so asking again soon after gets the same
 * answer. [checkNow], which Settings' Check calls, therefore opens Rune's page in the Play Store whenever Play offers
 * nothing: visiting the page refreshes what the Play Store app knows, and offers the update there.
 */
class AppUpdates(
    private val activity: ComponentActivity,
    private val manager: AppUpdateManager = AppUpdateManagerFactory.create(activity),
    private val fromPlay: Boolean = installedByPlay(activity),
) {
    // Whether a request to Play is under way. Main thread only.
    private var asking = false

    /** Starts installing the newer version Play has, or null if it has none, or this copy did not come from Play. */
    var install: (() -> Unit)? by mutableStateOf(null)
        private set

    /** Asks Play whether it has a newer version, unless a request is already under way. Main thread only. */
    fun check() {
        if (!fromPlay || asking) return
        ask { info, action -> if (info != null && action == UpdateAction.Resume) startFlow(info) }
    }

    // Each AppUpdateInfo starts at most one update, so a tap asks Play again for a fresh one.
    private val start: () -> Unit = {
        if (fromPlay && !asking) ask { info, action -> if (info != null && action != UpdateAction.None) startFlow(info) }
    }

    /**
     * Asks Play, even while [check]'s request is under way, and then does what [checkStep] says: starts the update Play has, as
     * [install] does, or opens Rune's page in the Play Store. Main thread only.
     */
    fun checkNow() {
        if (!fromPlay) return openStorePage(activity, PLAY_ID)
        ask { info, action ->
            if (info != null && checkStep(action) == CheckStep.Update) startFlow(info) else openStorePage(activity, PLAY_ID)
        }
    }

    /**
     * Asks Play about an update, offers it if there is one, and hands [then] what Play said and what to do about it, or two nulls if
     * the request failed.
     */
    private fun ask(then: (AppUpdateInfo?, UpdateAction?) -> Unit) {
        asking = true
        manager.appUpdateInfo
            .addOnSuccessListener { info ->
                asking = false
                val action = updateAction(info.updateAvailability(), info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE))
                if (action != UpdateAction.None) runeLog("update: version ${info.availableVersionCode()} $action")
                install = if (action == UpdateAction.None) null else start
                then(info, action)
            }
            .addOnFailureListener { e ->
                asking = false
                runeLog("update: asking Play failed: ${e::class.simpleName}: ${e.message}")
                then(null, null)
            }
    }

    private fun startFlow(info: AppUpdateInfo) {
        // Play's update is started over the activity, so only while it is in front of the user. Its result is not needed: a cancelled
        // update stays on offer, and one that succeeds restarts Rune.
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        try {
            manager.startUpdateFlowForResult(info, activity, AppUpdateOptions.defaultOptions(AppUpdateType.IMMEDIATE), UPDATE_REQUEST)
        } catch (e: Exception) {
            runeLog("update: starting failed: ${e::class.simpleName}: ${e.message}")
        }
    }

    companion object {
        /**
         * Updates that Play's fake says are waiting, as if Play had installed this copy and had a newer version, so that the dev
         * flavour can show Update (see [fakesUpdate]). Tapping Update, or Settings' Check, starts nothing.
         */
        fun faked(activity: ComponentActivity): AppUpdates {
            val fake = FakeAppUpdateManager(activity).apply { setUpdateAvailable(BuildConfig.VERSION_CODE + 1, AppUpdateType.IMMEDIATE) }
            return AppUpdates(activity, fake, fromPlay = true)
        }
    }
}

/** What to do about what Play says of an update. */
internal enum class UpdateAction {
    /** Nothing: there is no newer version, or it cannot be installed in the foreground. */
    None,

    /** Offer the newer version. */
    Offer,

    /** Resume the update already under way. */
    Resume,
}

/**
 * What to do given Play's [availability], one of [UpdateAvailability]'s values, and whether Play allows an immediate update,
 * [immediateAllowed]. An immediate update that was started and not finished is resumed, as Play's guidance asks.
 */
internal fun updateAction(availability: Int, immediateAllowed: Boolean): UpdateAction = when (availability) {
    UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS -> UpdateAction.Resume
    UpdateAvailability.UPDATE_AVAILABLE -> if (immediateAllowed) UpdateAction.Offer else UpdateAction.None
    else -> UpdateAction.None
}

/** What Settings' Check does once it has asked Play. */
internal enum class CheckStep {
    /** Start Play's update, as Home's Update does. */
    Update,

    /** Open Rune's page in the Play Store. */
    StorePage,
}

/**
 * What Settings' Check does given what Play said, [action], which is null if Play was not asked, because it did not install this
 * copy, or if the request failed. An update Play offers, or has under way, is started. Anything else opens the store page, since
 * Play's answer that it has nothing newer may be out of date.
 */
internal fun checkStep(action: UpdateAction?): CheckStep = when (action) {
    UpdateAction.Offer, UpdateAction.Resume -> CheckStep.Update
    UpdateAction.None, null -> CheckStep.StorePage
}

/** The addresses of the app [id]'s page in the Play Store app, then on Play's website, for a phone without the Play Store app. */
internal fun storePages(id: String): List<String> = listOf("market://details?id=$id", "https://play.google.com/store/apps/details?id=$id")

/** Opens the first of [storePages] that something on the phone handles. */
internal fun openStorePage(context: Context, id: String) {
    for (page in storePages(id)) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, page.toUri()))
            return
        } catch (e: ActivityNotFoundException) {
            runeLog("update: nothing opens $page")
        }
    }
}

/**
 * The id Play lists Rune under. The dev flavour's id adds `.dev` to it, which Play does not know, so Check in dev opens
 * this page too.
 */
internal const val PLAY_ID = "com.rkeelan.rune"

/** Whether Google Play installed this copy of the app. */
internal fun installedByPlay(context: Context): Boolean = runCatching {
    context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName == PLAY_STORE
}.getOrDefault(false)

private const val PLAY_STORE = "com.android.vending"

/** The request code Play's update is started with, whose result nothing reads. */
private const val UPDATE_REQUEST = 0x52A1
