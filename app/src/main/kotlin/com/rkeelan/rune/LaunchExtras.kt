package com.rkeelan.rune

import android.content.Intent
import com.rkeelan.rune.core.ImeWindowPolicy
import com.rkeelan.rune.documents.OpenAt

/** A file the dev flavour's launch extras name, and where to open it. */
data class LaunchFile(val key: String, val at: OpenAt)

/**
 * What the dev flavour's launch extras ask for, so that a script can start the app where it needs it:
 *
 * ```
 * adb shell am start -S -n com.rkeelan.rune.dev/com.rkeelan.rune.MainActivity --es path /sdcard/Download/rune-test/2gb.md --el offset 1000000
 * ```
 *
 * - `path` (a file's path, which needs `appops set com.rkeelan.rune.dev MANAGE_EXTERNAL_STORAGE allow`) or `uri` (a content URI, or a
 *   OneDrive file's key, `onedrive:<driveId>/<itemId>`) names the file, opened with the editor over Home.
 * - `offset` (a long) opens it at that byte, or `line` (a long, zero-based) at that line.
 * - `imeRadius` and `imeMargin` (ints) size the keyboard's window, and `imeQuiet` (a long, in milliseconds) sets how long the
 *   keyboard must be quiet before the window moves, to make it move more often under test.
 * - `copyLimit` (a long, in bytes) sets the largest file that opening copies into Rune's storage (see
 *   [com.rkeelan.rune.documents.DocumentHost.copyLimit]): 0 copies none, and a large limit lets `scripts/measure-copy.sh` time
 *   copies of larger files.
 * - `fakeUpdate` (a boolean) has Home offer Update, as it does when Play has a newer version of a copy Play installed (see
 *   [fakesUpdate]).
 *
 * Only the dev flavour reads them; elsewhere, and without `path` or `uri`, this is null.
 */
fun launchFile(intent: Intent, flavour: String = BuildConfig.FLAVOR): LaunchFile? {
    if (flavour != "dev") return null
    val key = intent.getStringExtra("path") ?: intent.getStringExtra("uri") ?: return null
    val offset = intent.getLongExtra("offset", -1)
    val line = intent.getLongExtra("line", -1)
    val at =
        when {
            offset >= 0 -> OpenAt.Offset(offset)
            line >= 0 -> OpenAt.Line(line)
            else -> OpenAt.Start
        }
    return LaunchFile(key, at)
}

/** Applies the launch extras' tuning of the keyboard's window and of copying files on opening to [app], in the dev flavour. */
fun applyTuning(intent: Intent, app: RuneApplication, flavour: String = BuildConfig.FLAVOR) {
    if (flavour != "dev") return
    val copyLimit = intent.getLongExtra("copyLimit", -1)
    if (copyLimit >= 0) app.host.copyLimit = copyLimit
    val radius = intent.getIntExtra("imeRadius", 0)
    val margin = intent.getIntExtra("imeMargin", 0)
    if (radius > 0 && margin > 0) app.windowPolicy = app.windowPolicy.copy(radius = radius, margin = margin)
    val quiet = intent.getLongExtra("imeQuiet", -1)
    if (quiet >= 0) app.windowPolicy = app.windowPolicy.copy(quietMillis = quiet)
}

/**
 * Whether the launch extras ask for an update that Play's fake says is waiting, so that Home shows Update, which otherwise only a
 * copy Play installed shows (see [AppUpdates.faked]). Only the dev flavour reads it.
 */
fun fakesUpdate(intent: Intent, flavour: String = BuildConfig.FLAVOR): Boolean = flavour == "dev" && intent.getBooleanExtra("fakeUpdate", false)
