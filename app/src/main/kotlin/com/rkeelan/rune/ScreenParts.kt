package com.rkeelan.rune

import android.os.SystemClock
import android.view.WindowInsetsController
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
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

/**
 * What a screen is padded by: the display cutout at its sides, and the keyboard only when [typing]. The screen's top pads itself for
 * the status bar and the cutout above, and its bar for the navigation bar below, so that their cloth runs behind both. Only the
 * editor, a folder whose bar names a new file, and a snippet's edit screen type, and the keyboard is never up on the screens they
 * open from, so no screen opens above a closing keyboard and then grows downward.
 */
@Composable
internal fun screenInsets(typing: Boolean = false): WindowInsets {
    val sides = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)
    return if (typing) sides.union(WindowInsets.ime) else sides
}

/** Draws the navigation handle light over a bar's cloth, if [overCloth], and otherwise as the paper behind it needs. */
@Composable
internal fun NavigationHandle(overCloth: Boolean) {
    val view = LocalView.current
    val light = !overCloth && !isSystemInDarkTheme()
    SideEffect {
        val flag = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        view.windowInsetsController?.setSystemBarsAppearance(if (light) flag else 0, flag)
    }
}

/** The height of the top of a screen below the status bar, which grows with the font scale only when its title and the line under it need more. */
internal val TOP_HEIGHT = 56.dp

/** The line under a screen's title, in italic. */
@Composable
internal fun subtitleStyle(): TextStyle = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic)

/** [text] in capitals, as labels are set, whose semantics, which TalkBack reads, keep it as it is written. */
@Composable
internal fun Capitals(text: String, modifier: Modifier = Modifier, style: TextStyle, colour: Color = Color.Unspecified) {
    Text(text.uppercase(), modifier.clearAndSetSemantics { this.text = AnnotatedString(text) }, color = colour, style = style, maxLines = 1)
}

/**
 * The top of a screen other than Home: cloth, with a back arrow stamped in gilt, the [title], and a [subtitle] line below it that is
 * always there, so that nothing below moves when it changes, and [below], if given, under them, as the editor's tabs are. Given
 * [onClose], as the picker's screens are, a × stamped in gilt ends the line the title is on.
 */
@Composable
fun ScreenTop(title: String, subtitle: String, onBack: () -> Unit, onClose: (() -> Unit)? = null, below: (@Composable () -> Unit)? = null) {
    ClothTop(below) {
        StampedIconButton(Icons.Back, "Back", enabled = true, onClick = onBack, modifier = Modifier.testTag("back"))
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(title, Modifier.testTag("title"), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, Modifier.testTag("subtitle"), style = subtitleStyle(), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onClose != null) StampedIconButton(Icons.Close, "Close", enabled = true, onClick = onClose, modifier = Modifier.testTag("close"))
    }
}
