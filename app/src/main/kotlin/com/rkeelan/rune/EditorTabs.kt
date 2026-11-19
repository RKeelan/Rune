package com.rkeelan.rune

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rkeelan.rune.documents.ListedDocument
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.documents.RestoredDocument
import com.rkeelan.rune.documents.SaveState

/** The height of the editor's row of tabs, under its title. */
internal val TAB_STRIP_HEIGHT = 48.dp

/** How far below the top of the strip a tab's face starts, so that the shown tab rises from the paper into the cloth. */
private val TAB_INSET = 8.dp

/** The target of a tab's ×, the strip's full height, square, though the × drawn is 18 dp. */
private val CLOSE_TARGET = TAB_STRIP_HEIGHT

/**
 * The editor's tabs, one for each document in [tabs], in their order, under its title: each with whether it has unsaved edits, edits
 * to check, or is opening or reloading, its name, and a × that closes it, disabled while it is saving or reloading. The tab of
 * [shown] is paper, joined to the page below. A tab not yet opened again since Android killed Rune has its name in italic. Tapping a
 * tab calls [onSelect], and its × [onClose]. After the tabs, which scroll sideways when they overflow, a + calls [onPlus]. [state]
 * is the row's scroll, which outlives the screen showing each tab.
 */
@Composable
internal fun TabStrip(
    tabs: List<ListedDocument>,
    shown: String,
    opening: Set<String>,
    state: LazyListState,
    onSelect: (ListedDocument) -> Unit,
    onClose: (ListedDocument) -> Unit,
    onPlus: () -> Unit,
) {
    val index = tabs.indexOfFirst { it.key == shown }
    // The shown tab is scrolled into view, at the start if it is beyond either edge.
    LaunchedEffect(shown, tabs.size) {
        if (index < 0) return@LaunchedEffect
        val visible = state.layoutInfo.visibleItemsInfo
        val item = visible.firstOrNull { it.index == index }
        val end = state.layoutInfo.viewportEndOffset
        if (item == null || item.offset < 0 || item.offset + item.size > end) state.scrollToItem(index)
    }
    Row(Modifier.fillMaxWidth().height(TAB_STRIP_HEIGHT).testTag("tabs"), verticalAlignment = Alignment.Bottom) {
        LazyRow(Modifier.weight(1f).fillMaxHeight(), state = state, verticalAlignment = Alignment.Bottom) {
            itemsIndexed(tabs, key = { _, tab -> tab.key }) { at, tab ->
                // A hairline between two tabs neither of which is shown.
                val divided = at > 0 && at != index && at - 1 != index
                Tab(tab, tab.key == shown, tab.key in opening, divided, onSelect = { onSelect(tab) }, onClose = { onClose(tab) })
            }
        }
        PlusButton(onPlus)
    }
}

/** What marks a tab: the document opening, edited, or with edits to check, or nothing. */
private enum class Mark { NONE, OPENING, EDITED, CHECK }

private fun markOf(tab: ListedDocument, opening: Boolean): Mark = when {
    opening || tab.isReloading -> Mark.OPENING
    tab.suspect -> Mark.CHECK
    tab.dirty -> Mark.EDITED
    else -> Mark.NONE
}

@Composable
private fun Tab(tab: ListedDocument, shown: Boolean, opening: Boolean, divided: Boolean, onSelect: () -> Unit, onClose: () -> Unit) {
    val colours = MaterialTheme.colorScheme
    val rune = LocalRuneColours.current
    val face = RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)
    val text = if (shown) colours.onSurface else rune.gilt
    val closable = !tab.isSaving && !tab.isReloading
    Box(
        Modifier
            .fillMaxHeight()
            .semantics {
                selected = shown
                testTagsAsResourceId = true
            }
            .testTag("tab"),
    ) {
        if (shown) {
            Box(Modifier.matchParentSize().padding(top = TAB_INSET).background(colours.background, face).border(1.dp, colours.onSurfaceVariant, face))
            // The paper runs on into the page, over the foot of the border and of the cloth's edge.
            Box(Modifier.matchParentSize().padding(start = 1.dp, end = 1.dp, top = TAB_STRIP_HEIGHT - 2.dp).background(colours.background))
        } else if (divided) {
            Box(Modifier.align(Alignment.CenterStart).padding(top = TAB_INSET).size(1.dp, 16.dp).background(rune.gilt.copy(alpha = 0.32f)))
        }
        // The whole height of the row, so that the × has a 48 dp target; what is drawn sits in the tab's face, below its inset.
        Row(
            Modifier
                .fillMaxHeight()
                .clickable(role = Role.Tab, onClick = onSelect)
                .padding(start = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.padding(top = TAB_INSET)) { TabMark(markOf(tab, opening), if (shown) colours.primary else rune.gilt) }
            Text(
                tab.name,
                Modifier.padding(start = 2.dp, top = TAB_INSET).widthIn(max = 136.dp).testTag("tab-name"),
                style = MaterialTheme.typography.bodyMedium.copy(fontStyle = if (tab is RestoredDocument) FontStyle.Italic else FontStyle.Normal),
                color = text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(
                Modifier
                    .size(CLOSE_TARGET)
                    .clickable(enabled = closable, role = Role.Button, onClick = onClose)
                    .semantics { contentDescription = "Close ${tab.name}" }
                    .padding(top = TAB_INSET)
                    .testTag("tab-close"),
                contentAlignment = Alignment.Center,
            ) {
                val cross =
                    when {
                        shown && closable -> colours.onSurfaceVariant
                        shown -> colours.outline
                        closable -> rune.gilt
                        else -> rune.burnished
                    }
                Icon(Icons.Close, contentDescription = null, Modifier.size(18.dp), tint = cross)
            }
        }
        // How far a save has come, along the top of the tab.
        val save = (tab as? OpenDocument)?.saveState as? SaveState.Saving
        if (save != null) {
            Box(
                Modifier
                    .matchParentSize()
                    .padding(start = 10.dp, end = 10.dp, top = 11.dp, bottom = TAB_STRIP_HEIGHT - 14.dp)
                    .background(if (shown) colours.outlineVariant else rune.burnished),
            ) {
                Box(Modifier.fillMaxWidth(save.fraction.coerceIn(0f, 1f)).fillMaxHeight().background(if (shown) colours.primary else rune.gilt))
            }
        }
    }
}

/** The mark before a tab's name, 14 dp wide whether or not there is one, so that names line up. */
@Composable
private fun TabMark(mark: Mark, colour: Color) {
    Box(Modifier.size(width = 14.dp, height = 20.dp), contentAlignment = Alignment.Center) {
        when (mark) {
            Mark.NONE -> Unit

            Mark.EDITED -> Box(Modifier.size(7.dp).background(colour, CircleShape))

            Mark.CHECK -> Box(
                Modifier.size(6.dp).rotate(45f).drawBehind {
                    val width = 1.5.dp.toPx()
                    drawRect(colour, Offset(width / 2, width / 2), Size(size.width - width, size.height - width), style = Stroke(width))
                },
            )

            Mark.OPENING -> Icon(Icons.Hourglass, contentDescription = "Opening", Modifier.size(14.dp), tint = colour)
        }
    }
}

/** The + after the tabs, stamped in gilt, which opens the picker where the file shown is, to open a file or make one. */
@Composable
private fun PlusButton(onPlus: () -> Unit) {
    StampedIconButton(Icons.Plus, "Open or make a file", enabled = true, onClick = onPlus, modifier = Modifier.testTag("tabs-plus"))
}
