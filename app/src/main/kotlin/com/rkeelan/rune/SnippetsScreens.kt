package com.rkeelan.rune

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.innerShadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rkeelan.rune.core.Snippet
import com.rkeelan.rune.core.SnippetDate
import com.rkeelan.rune.core.SnippetRules
import com.rkeelan.rune.core.SnippetText
import com.rkeelan.rune.core.TypeTyped
import kotlinx.coroutines.delay
import java.time.Clock

/** The file types the edit screen always offers as chips, after All files. */
private val USUAL_TYPES = listOf("md", "mdx", "txt")

/** Keeps a list of file types as the activity is made again. */
private val TYPES = listSaver<List<String>, String>(save = { it }, restore = { it })

/**
 * The snippets, as Settings' Snippets row opens them: each a row with its trigger, its text, with the cursor's place and its dates
 * marked, and the file types it is offered in. Tapping one calls [onOpen] with its index, and Add in the bar with null, for a new
 * one. [snackbar], if given, lies over the foot of the list, saying what was deleted, with Undo, which calls [onUndo].
 */
@Composable
fun SnippetsScreen(snippets: List<Snippet>, onOpen: (Int?) -> Unit, onBack: () -> Unit, snackbar: String? = null, onUndo: () -> Unit = {}) {
    NavigationHandle(overCloth = true)
    Column(Modifier.fillMaxSize().windowInsetsPadding(screenInsets())) {
        ScreenTop("Snippets", subtitle = "Type a trigger, then tap its chip", onBack = onBack)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            SnippetList(snippets, onOpen)
            if (snackbar != null) Box(Modifier.align(Alignment.BottomCenter)) { UndoSnackbar(snackbar, onUndo) }
        }
        ClothBar(BUTTON_BAR_HEIGHT) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                ToolButton("Add", onClick = { onOpen(null) }, Modifier.weight(1f).testTag("add-snippet"))
            }
        }
    }
}

/**
 * Ends the offer to undo deleting a snippet once it has stood for [UNDO_MILLIS], as an offer to undo closing a document does, on
 * whichever screen shows it, the snippets or Settings, or none.
 */
@Composable
internal fun SnippetUndoOffer(preferences: Preferences) {
    val offer = preferences.deletedSnippet ?: return
    LaunchedEffect(offer) {
        delay(UNDO_MILLIS)
        preferences.expire(offer)
    }
}

/** The snippets' rows, or what to do when there are none. */
@Composable
private fun SnippetList(snippets: List<Snippet>, onOpen: (Int?) -> Unit) {
    LazyColumn(Modifier.fillMaxSize()) {
        if (snippets.isEmpty()) {
            item {
                Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                    Text(
                        "No snippets. Add makes one.",
                        Modifier.testTag("no-snippets"),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        itemsIndexed(snippets) { index, snippet -> SnippetRow(snippet, onClick = { onOpen(index) }, Modifier.testTag("snippet-$index")) }
    }
}

/** A snippet's row: its trigger, then its text on one line, then its file types and whether it wants the start of a line. */
@Composable
private fun SnippetRow(snippet: Snippet, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colours = MaterialTheme.colorScheme
    val mono = monoFamily()
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Text(
            snippet.trigger,
            style = MaterialTheme.typography.bodyLarge.copy(fontFamily = mono),
            color = colours.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            shownText(snippet, colours.primary, mono),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = mono),
            color = colours.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(typesText(snippet), style = MaterialTheme.typography.bodySmall, color = colours.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A snippet's text on one line, as its row shows it: each line break as ⏎, and its marks drawn as [withMarks] draws them. */
private fun shownText(snippet: Snippet, colour: Color, mono: FontFamily) = withMarks(SnippetText.marked(snippet.parts).replace("\n", " ⏎ "), colour, mono)

/**
 * What stands for the cursor's mark on screen: a full-height bar, like the editor's caret. No bundled font has `‸`, which the system's
 * fallback draws small and below the baseline, so each `‸` is drawn as this character instead, one for one, which keeps every offset
 * in the text as it is. IBM Plex Mono has it; Source Serif 4 does not, so it is always set in [mono].
 */
internal const val SHOWN_CURSOR = "│"

/**
 * [text] as the screens show it, with each cursor's mark as [SHOWN_CURSOR] in [mono] at 600, and each date's mark, all in [colour].
 * The marks keep the text's size and baseline, so no line is taller for holding one.
 */
internal fun withMarks(text: String, colour: Color, mono: FontFamily): AnnotatedString = buildAnnotatedString {
    append(text.replace(SnippetText.CURSOR, SHOWN_CURSOR))
    val caret = SpanStyle(colour, fontWeight = FontWeight.SemiBold, fontFamily = mono)
    for ((mark, style) in listOf(SnippetText.CURSOR to caret, SnippetText.DATE to SpanStyle(colour))) {
        var at = text.indexOf(mark)
        while (at >= 0) {
            addStyle(style, at, at + mark.length)
            at = text.indexOf(mark, at + mark.length)
        }
    }
}

/** The file types a snippet is offered in, as "md, mdx" or "All files", and " · Start of a line" if it wants one. */
internal fun typesText(snippet: Snippet): String =
    (if (snippet.types.isEmpty()) "All files" else snippet.types.joinToString(", ")) + if (snippet.lineStart) " · Start of a line" else ""

/**
 * The edit screen of the snippet [index] among [Preferences.snippets], or of a new one if [index] is null: its trigger, its text,
 * with Cursor here and Date here, which mark the cursor's place and the date's in it, the file types it is offered in, as chips,
 * with a field for another type, and whether it wants the start of a line. The chips are All files, md, mdx, and txt, the types of
 * [recentTypes], those the snippets already use, and any added in the field. Save checks the trigger and the text, saying under each
 * what it refuses, and saves the snippet and calls [onDone] if it refuses neither. Delete deletes it, offering Undo (see
 * [Preferences.deleteSnippet]), and Cancel and Back leave it as it was, each calling [onDone].
 */
@Composable
fun SnippetScreen(index: Int?, preferences: Preferences, recentTypes: List<String>, onDone: () -> Unit) {
    val snippets = preferences.snippets
    val original = index?.let { snippets.getOrNull(it) }
    val trigger = rememberTextFieldState(original?.trigger.orEmpty(), initialSelection = TextRange.Zero)
    val text = rememberTextFieldState(original?.let { SnippetText.marked(it.parts) }.orEmpty(), initialSelection = TextRange.Zero)
    val other = rememberTextFieldState()
    var types by rememberSaveable(stateSaver = TYPES) { mutableStateOf(original?.types.orEmpty()) }
    // The types added in the field, which stay as chips once chosen, so that taking one off leaves it to choose again.
    var added by rememberSaveable(stateSaver = TYPES) { mutableStateOf(emptyList()) }
    var lineStart by rememberSaveable { mutableStateOf(original?.lineStart ?: false) }
    var triggerRefused by rememberSaveable { mutableStateOf<String?>(null) }
    var textRefused by rememberSaveable { mutableStateOf<String?>(null) }
    var typeRefused by rememberSaveable { mutableStateOf<String?>(null) }
    val textFocus = remember { FocusRequester() }
    val today = SnippetDate.format(SnippetDate.today(Clock.systemDefaultZone()))

    fun save() {
        val others = snippets.filterIndexed { at, _ -> original == null || at != index }
        triggerRefused = SnippetRules.triggerProblem(trigger.text.toString(), types, others)
        textRefused = SnippetRules.textProblem(text.text.toString())
        if (triggerRefused != null || textRefused != null) return
        val saved = Snippet(trigger.text.toString(), SnippetText.parts(text.text.toString()), types.toList(), lineStart)
        preferences.snippets = if (original == null) snippets + saved else snippets.mapIndexed { at, it -> if (at == index) saved else it }
        onDone()
    }

    fun toggle(type: String?) {
        types = if (type == null) {
            emptyList()
        } else if (type in types) {
            types - type
        } else {
            types + type
        }
        triggerRefused = null
    }

    fun addType() {
        when (val typed = SnippetRules.fileType(other.text.toString())) {
            is TypeTyped.Refused -> typeRefused = typed.message

            is TypeTyped.Accepted -> {
                if (typed.type !in types) types = types + typed.type
                if (typed.type !in added) added = added + typed.type
                other.clearText()
                typeRefused = null
                triggerRefused = null
            }
        }
    }

    NavigationHandle(overCloth = true)
    Column(Modifier.fillMaxSize().windowInsetsPadding(screenInsets(typing = true))) {
        ScreenTop(original?.trigger ?: "New snippet", subtitle = "Snippets", onBack = onDone)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            SectionLabel("Trigger")
            PaperField(
                trigger,
                onEdited = { triggerRefused = null },
                refused = triggerRefused != null,
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("trigger-field"),
            )
            Help(triggerRefused ?: "Typing it in a document offers the text in a chip at the cursor.", triggerRefused != null, "trigger-help")
            Spacer(Modifier.height(10.dp))
            SectionLabel("Text")
            PaperField(
                text,
                onEdited = { textRefused = null },
                refused = textRefused != null,
                singleLine = false,
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp).focusRequester(textFocus).testTag("text-field"),
                marks = true,
            )
            Help(
                textRefused ?: "${SnippetText.CURSOR} marks where the cursor goes, and ${SnippetText.DATE} becomes today's date, as $today.",
                textRefused != null,
                "text-help",
                marks = true,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ClothButton("Cursor here", onClick = {
                    val edited = cursorHere(TextFieldValue(text.text.toString(), text.selection))
                    text.edit {
                        replace(0, length, edited.text)
                        selection = edited.selection
                    }
                    textRefused = null
                    textFocus.requestFocus()
                }, Modifier.testTag("cursor-here"))
                ClothButton("Date here", onClick = {
                    val edited = dateHere(TextFieldValue(text.text.toString(), text.selection))
                    text.edit {
                        replace(0, length, edited.text)
                        selection = edited.selection
                    }
                    textRefused = null
                    textFocus.requestFocus()
                }, Modifier.testTag("date-here"))
            }
            Spacer(Modifier.height(10.dp))
            SectionLabel("File types")
            val offered = (USUAL_TYPES + recentTypes + snippets.flatMap { it.types } + types + added).distinct()
            FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TypeChip("All files", chosen = types.isEmpty(), capitals = true, onClick = { toggle(null) }, Modifier.testTag("type-all"))
                for (type in offered) TypeChip(type, chosen = type in types, capitals = false, onClick = { toggle(type) }, Modifier.testTag("type-$type"))
            }
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PaperField(
                    other,
                    onEdited = { typeRefused = null },
                    refused = typeRefused != null,
                    singleLine = true,
                    placeholder = "Other type",
                    onDone = ::addType,
                    modifier = Modifier.width(160.dp).testTag("type-field"),
                )
                ClothButton("Add", onClick = ::addType, Modifier.testTag("add-type"))
            }
            Help(typeRefused ?: "Offered only in files of these types.", typeRefused != null, "type-help")
            SwitchRow(
                "Only at the start of a line",
                checked = lineStart,
                onChange = { lineStart = it },
                Modifier.testTag("line-start"),
                detail = "Offered only when the trigger is all there is before the cursor on its line.",
                sides = 0.dp,
            )
        }
        ClothBar(BUTTON_BAR_HEIGHT) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ToolButton("Delete", onClick = {
                    if (original != null) {
                        preferences.deleteSnippet(index)
                        onDone()
                    }
                }, Modifier.weight(1f).testTag("delete-snippet"), enabled = original != null)
                ToolButton("Cancel", onClick = onDone, Modifier.weight(1f).testTag("cancel-snippet"))
                ToolButton("Save", onClick = ::save, Modifier.weight(1f).testTag("save-snippet"))
            }
        }
    }
}

/** [value] with the cursor's mark moved to its cursor, or the start of its selection, and the cursor after the mark. */
internal fun cursorHere(value: TextFieldValue): TextFieldValue {
    val at = value.selection.min
    val before = value.text.substring(0, at).replace(SnippetText.CURSOR, "")
    val after = value.text.substring(at).replace(SnippetText.CURSOR, "")
    return TextFieldValue(before + SnippetText.CURSOR + after, TextRange(before.length + SnippetText.CURSOR.length))
}

/** [value] with the date's mark in place of its selection, and the cursor after the mark. */
internal fun dateHere(value: TextFieldValue): TextFieldValue {
    val start = value.selection.min
    val text = value.text.substring(0, start) + SnippetText.DATE + value.text.substring(value.selection.max)
    return TextFieldValue(text, TextRange(start + SnippetText.DATE.length))
}

/** A label above a part of a form, in small capitals in primary, as Home's section labels are. */
@Composable
private fun SectionLabel(text: String) {
    Capitals(text, Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.labelSmall, colour = MaterialTheme.colorScheme.primary)
}

/** What a field is for, below it, in muted ink, or what it refuses, in error. It keeps its line while empty, so nothing moves. */
@Composable
private fun Help(text: String, refused: Boolean, tag: String, marks: Boolean = false) {
    Text(
        if (marks && !refused) withMarks(text, MaterialTheme.colorScheme.primary, monoFamily()) else AnnotatedString(text),
        Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 6.dp).heightIn(min = 18.dp).testTag(tag),
        style = MaterialTheme.typography.bodySmall,
        color = if (refused) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * A text field on the paper, in IBM Plex Mono: the paper, with a 1 dp border and an inner shadow along its top, so that it reads
 * as a well in the page. A value [refused] gives it a 2 dp border in error inside its edge. [placeholder], if given, shows while it
 * is empty, and the keyboard's Done calls [onDone] in a field of one line. With [marks], its marks are drawn as [withMarks] draws them.
 */
@Composable
private fun PaperField(
    state: TextFieldState,
    onEdited: () -> Unit,
    refused: Boolean,
    singleLine: Boolean,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    onDone: (() -> Unit)? = null,
    marks: Boolean = false,
) {
    val colours = MaterialTheme.colorScheme
    val runeColours = LocalRuneColours.current
    val shape = MaterialTheme.shapes.extraSmall
    val mono = monoFamily()
    val edited by rememberUpdatedState(onEdited)
    LaunchedEffect(state) {
        var previous = state.text.toString()
        snapshotFlow { state.text.toString() }.collect { current ->
            if (current != previous) edited()
            previous = current
        }
    }
    val style = TextStyle(fontFamily = mono, fontSize = 16.sp, lineHeight = 22.sp, color = colours.onSurface)
    CompositionLocalProvider(LocalTextSelectionColors provides TextSelectionColors(handleColor = colours.primary, backgroundColor = runeColours.selection)) {
        BasicTextField(
            state = state,
            modifier = modifier,
            lineLimits = if (singleLine) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(),
            textStyle = style,
            outputTransformation = if (marks) {
                OutputTransformation {
                    val marked = withMarks(asCharSequence().toString(), colours.primary, mono)
                    var cursor = asCharSequence().indexOf(SnippetText.CURSOR)
                    while (cursor >= 0) {
                        replace(cursor, cursor + SnippetText.CURSOR.length, SHOWN_CURSOR)
                        cursor = asCharSequence().indexOf(SnippetText.CURSOR, cursor + SHOWN_CURSOR.length)
                    }
                    for (span in marked.spanStyles) addStyle(span.item, span.start, span.end)
                }
            } else {
                null
            },
            cursorBrush = SolidColor(colours.primary),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                imeAction = if (singleLine) ImeAction.Done else ImeAction.Default,
            ),
            onKeyboardAction = { onDone?.invoke() },
            decorator = { field ->
                Box(
                    Modifier
                        .clip(shape)
                        .background(colours.surface)
                        .innerShadow(shape, FIELD_SHADOW)
                        .border(1.dp, runeColours.paperFieldBorder, shape)
                        .then(if (refused) Modifier.border(2.dp, colours.error, shape) else Modifier)
                        .padding(12.dp),
                ) {
                    if (placeholder != null && state.text.isEmpty()) Text(placeholder, style = style.copy(color = colours.onSurfaceVariant), maxLines = 1)
                    field()
                }
            },
        )
    }
}

/**
 * A file type's chip, 40 dp high in a 48 dp target: paper with a 1 dp border of outline and its label in ink, or, [chosen], cloth
 * with its label and a check stamped in gilt. Each keeps room for the check, so that no chip moves when one is chosen. [capitals]
 * sets the label as labels are, for All files; a type is in IBM Plex Mono, as it is typed.
 */
@Composable
private fun TypeChip(label: String, chosen: Boolean, capitals: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colours = MaterialTheme.colorScheme
    val runeColours = LocalRuneColours.current
    val shape = MaterialTheme.shapes.extraSmall
    Box(
        modifier
            .minimumInteractiveComponentSize()
            .height(40.dp)
            .widthIn(min = 48.dp)
            .clip(shape)
            .then(if (chosen) Modifier.cloth() else Modifier.border(1.dp, colours.outline, shape))
            .toggleable(
                chosen,
                interactionSource = null,
                indication = if (chosen) sinkPress(shape) else shadePress(shape),
                role = Role.Checkbox,
                onValueChange = { onClick() },
            ).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(CHIP_CHECK)) { if (chosen) StampedIcon(Icons.Check, null, runeColours.gilt, CHIP_CHECK) }
            Spacer(Modifier.width(4.dp))
            val colour = if (chosen) runeColours.gilt else colours.onSurface
            if (capitals) {
                val style = MaterialTheme.typography.labelLarge
                Capitals(label, style = if (chosen) style.stamped() else style, colour = colour)
            } else {
                val style = TextStyle(fontFamily = monoFamily(), fontSize = 15.sp, lineHeight = 20.sp)
                Text(label, style = if (chosen) style.stamped() else style, color = colour, maxLines = 1)
            }
        }
    }
}

/** The check in a chosen type's chip. */
private val CHIP_CHECK = 16.dp
