package com.rkeelan.rune

import android.os.SystemClock
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * How long opening or saving a file takes before the screen offers to cancel it, in place of the controls the thumb is on. An
 * ordinary open or save is over by then, so the offer never flashes in place of the controls.
 */
internal const val OFFER_CANCEL_MILLIS = 1_000L

/** The milliseconds since [since], a [SystemClock.elapsedRealtime], counted on each second; null while [since] is. */
@Composable
internal fun waitedFor(since: Long?): Long? {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    if (since != null) {
        LaunchedEffect(since) {
            while (true) {
                now = SystemClock.elapsedRealtime()
                delay(1_000 - (now - since).mod(1_000L))
            }
        }
    }
    return since?.let { (now - it).coerceAtLeast(0) }
}

/** Material 3 in the wallpaper's colours, light or dark to follow the system. */
@Composable
fun RuneTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colours = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = colours, content = content)
}

/**
 * Pads a screen for the system bars and the display cutout, and for the keyboard only when [typing]. Only the editor, and a folder
 * whose bar names a new file, type, and the keyboard is never up on the screens they open from, so no screen opens above a closing
 * keyboard and then grows downward.
 */
internal fun Modifier.screenPadding(typing: Boolean = false): Modifier {
    val padded = systemBarsPadding().displayCutoutPadding()
    return if (typing) padded.imePadding() else padded
}

/**
 * The top of a screen other than Home: a back arrow, the [title], and a [subtitle] line below it that is always there, so that
 * nothing below moves when it changes, with [trailing] content at the end.
 */
@Composable
fun ScreenTop(title: String, subtitle: String, onBack: () -> Unit, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack, modifier = Modifier.testTag("back")) {
            Icon(Icons.Back, contentDescription = "Back")
        }
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(title, Modifier.testTag("title"), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subtitle,
                Modifier.testTag("subtitle"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        trailing()
    }
}
