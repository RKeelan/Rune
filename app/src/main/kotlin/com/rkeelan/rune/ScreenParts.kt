package com.rkeelan.rune

import android.os.SystemClock
import android.view.WindowInsetsController
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
 * What a screen is padded by: the status bar and the display cutout, and the keyboard only when [typing]. Below, the screen's bar pads
 * itself for the navigation bar, so that its cloth runs behind the navigation handle. Only the editor, and a folder whose bar names a
 * new file, type, and the keyboard is never up on the screens they open from, so no screen opens above a closing keyboard and then
 * grows downward.
 */
@Composable
internal fun screenInsets(typing: Boolean = false): WindowInsets {
    val sides = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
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

/** The height of the top of a screen, which grows with the font scale only when its title and the line under it need more. */
internal val TOP_HEIGHT = 56.dp

/** A 1 dp line of [colour] along the bottom, such as the rule under the top of a screen. */
internal fun Modifier.ruleBelow(colour: Color): Modifier = drawBehind {
    val width = 1.dp.toPx()
    drawRect(colour, Offset(0f, size.height - width), Size(size.width, width))
}

/** The line under a screen's title, in italic. */
@Composable
internal fun subtitleStyle(): TextStyle = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic)

/** [text] in capitals, as labels are set, whose semantics, which TalkBack reads, keep it as it is written. */
@Composable
internal fun Capitals(text: String, modifier: Modifier = Modifier, style: TextStyle, colour: Color = Color.Unspecified) {
    Text(text.uppercase(), modifier.clearAndSetSemantics { this.text = AnnotatedString(text) }, color = colour, style = style, maxLines = 1)
}

/**
 * The top of a screen other than Home: a back arrow, the [title], and a [subtitle] line below it that is always there, so that
 * nothing below moves when it changes, with [trailing] content at the end, and a rule along its bottom.
 */
@Composable
fun ScreenTop(title: String, subtitle: String, onBack: () -> Unit, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = TOP_HEIGHT).ruleBelow(MaterialTheme.colorScheme.outlineVariant),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PaperIconButton(Icons.Back, "Back", onClick = onBack, modifier = Modifier.testTag("back"))
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(title, Modifier.testTag("title"), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subtitle,
                Modifier.testTag("subtitle"),
                style = subtitleStyle(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        trailing()
    }
}
