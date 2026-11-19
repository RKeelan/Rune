package com.rkeelan.rune

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.rkeelan.rune.core.TextCount
import com.rkeelan.rune.documents.WordCounting
import java.text.NumberFormat
import androidx.compose.ui.graphics.shadow.Shadow as BoxShadow

/**
 * The word count box, over the editor, which takes no edits while it is up: the words and characters in the file, in the selection,
 * and before and after it, each filled in as [counting] makes it, with how far the count has got. Close, Back, and a tap outside it
 * call [onClose].
 */
@Composable
internal fun WordCountBox(counting: WordCounting, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose) {
        val colours = MaterialTheme.colorScheme
        val shape = MaterialTheme.shapes.extraSmall
        val shadow = BoxShadow(radius = 22.dp, color = LocalRuneColours.current.shadow, offset = DpOffset(0.dp, 8.dp))
        Column(
            Modifier
                .semantics { testTagsAsResourceId = true }
                .testTag("word-count")
                .widthIn(max = 360.dp)
                .dropShadow(shape, shadow)
                .clip(shape)
                .background(colours.surfaceContainer)
                .border(1.dp, colours.outlineVariant, shape)
                .padding(start = 24.dp, top = 20.dp, end = 16.dp, bottom = 8.dp),
        ) {
            Text("Word count", style = MaterialTheme.typography.titleMedium, color = colours.primary)
            Spacer(Modifier.height(12.dp))
            CountRow("", "Words", "Characters", heading = true, tag = "heading")
            CountRow("File", counting.file, "file")
            if (counting.hasSelection) {
                CountRow("Selection", counting.selection, "selection")
            } else {
                Row(Modifier.fillMaxWidth().heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
                    Label("Selection")
                    Text(
                        "No selection",
                        Modifier.weight(1f).testTag("selection-none"),
                        style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
                        color = colours.onSurfaceVariant,
                        textAlign = TextAlign.End,
                    )
                }
            }
            CountRow("Before", counting.before, "before")
            CountRow("After", counting.after, "after")
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val status =
                    counting.failed ?: if (counting.done) "" else "Counting… ${(counting.fraction * 100).toInt()}%"
                Text(
                    status,
                    Modifier.weight(1f).testTag("word-count-status"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (counting.failed != null) colours.error else colours.onSurfaceVariant,
                )
                ClothButton("Close", onClose, Modifier.testTag("word-count-close"))
            }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, Modifier.width(88.dp), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
}

/** A row of the box: [label], then the words and characters of [count], or a dash while it is being counted. */
@Composable
private fun CountRow(label: String, count: TextCount?, tag: String) {
    val format = NumberFormat.getIntegerInstance()
    CountRow(label, count?.let { format.format(it.words) } ?: "–", count?.let { format.format(it.characters) } ?: "–", tag = tag)
}

@Composable
private fun CountRow(label: String, words: String, characters: String, heading: Boolean = false, tag: String = "") {
    val colours = MaterialTheme.colorScheme
    val style =
        if (heading) {
            MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic)
        } else {
            MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum")
        }
    val colour: Color = if (heading) colours.onSurfaceVariant else colours.onSurface
    Row(Modifier.fillMaxWidth().heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
        Label(label)
        Text(words, Modifier.weight(1f).testTag("$tag-words"), style = style, color = colour, textAlign = TextAlign.End)
        Text(characters, Modifier.weight(1.3f).padding(end = 8.dp).testTag("$tag-characters"), style = style, color = colour, textAlign = TextAlign.End)
    }
}
