package com.rkeelan.rune

import android.view.KeyEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.innerShadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rkeelan.rune.core.search.Compiled
import com.rkeelan.rune.core.search.SearchOptions
import com.rkeelan.rune.documents.DocumentSearch
import java.text.NumberFormat

/**
 * What the editor's search keeps beyond one document: whether the search bar is open, which it stays as the tabs are switched; the
 * pattern last searched for; and the toggles.
 */
@Stable
interface SearchSettings {
    var searchOpen: Boolean
    var lastSearch: String
    var searchOptions: SearchOptions
}

/** [SearchSettings] kept in memory only, for an editor shown without the app's preferences. */
class MemorySearchSettings : SearchSettings {
    override var searchOpen by mutableStateOf(false)
    override var lastSearch by mutableStateOf("")
    override var searchOptions by mutableStateOf(SearchOptions())
}

/** What the search bar's keys do, as [searchShortcut] finds them. */
internal enum class SearchKey { OPEN, CLOSE, NEXT, PREVIOUS, MATCH_CASE, WHOLE_WORD, REGEX }

/**
 * What a key pressed in the editor or in the search field does to the search, or null for nothing: Ctrl+F opens it; while it is
 * [open], Escape closes it, F3 goes to the next match and Shift+F3 to the previous, as do Enter and Shift+Enter in the field
 * ([inField]), and Alt+C, Alt+W, and Alt+R toggle Match Case, Whole Word, and Regular Expression.
 */
internal fun searchShortcut(event: KeyEvent, open: Boolean, inField: Boolean): SearchKey? {
    if (event.action != KeyEvent.ACTION_DOWN) return null
    val ctrl = event.isCtrlPressed
    val alt = event.isAltPressed
    val shift = event.isShiftPressed
    return when {
        event.keyCode == KeyEvent.KEYCODE_F && ctrl && !alt && !shift -> SearchKey.OPEN

        !open -> null

        event.keyCode == KeyEvent.KEYCODE_ESCAPE -> SearchKey.CLOSE

        event.keyCode == KeyEvent.KEYCODE_F3 && !ctrl && !alt -> if (shift) SearchKey.PREVIOUS else SearchKey.NEXT

        inField && (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) && !ctrl && !alt ->
            if (shift) SearchKey.PREVIOUS else SearchKey.NEXT

        alt && !ctrl && event.keyCode == KeyEvent.KEYCODE_C -> SearchKey.MATCH_CASE

        alt && !ctrl && event.keyCode == KeyEvent.KEYCODE_W -> SearchKey.WHOLE_WORD

        alt && !ctrl && event.keyCode == KeyEvent.KEYCODE_R -> SearchKey.REGEX

        else -> null
    }
}

/** [text] with each character a regular expression gives a meaning to escaped, so that it is found as written. */
internal fun escapeRegex(text: String): String = buildString {
    for (c in text) {
        if (c in "\\^$.|?*+()[]{}") append('\\')
        append(c)
    }
}

/**
 * What the search bar's count says: how far [search] has got, or why the [pattern] does not compile, if it does not: "Not supported"
 * for a feature RE2/J lacks, "Too long" past what Rune compiles, and otherwise "Invalid".
 */
internal fun searchCount(pattern: String, invalid: Compiled.Invalid?, search: DocumentSearch?): String {
    if (pattern.isEmpty()) return ""
    if (invalid != null) {
        return when (invalid.problem) {
            Compiled.Problem.MISTAKE -> "Invalid"
            Compiled.Problem.UNSUPPORTED -> "Not supported"
            Compiled.Problem.TOO_LONG -> "Too long"
        }
    }
    if (search == null) return ""
    if (search.failure != null) return "Failed"
    val status = search.status
    val format = NumberFormat.getIntegerInstance()
    return when {
        status.found == 0L -> if (status.complete) "No results" else "…"
        status.complete -> "${search.rank?.let(format::format) ?: "?"} of ${format.format(status.found)}"
        else -> "? of ${format.format(status.found)}+"
    }
}

/** A document long enough that its search shows how far it has got, in a line along the foot of the field. */
private const val SHOWS_PROGRESS = 1L shl 20

/**
 * The search bar, in place of the editor's bar: the field holding the pattern, [field], with Match Case, Whole Word, and Regular
 * Expression set into its end; how far [search] has got; Previous and Next, which [onPrevious] and [onNext] go to; and Close. While a
 * large document is being searched, a line along the field's foot shows how far. A pattern that does not compile ([invalid]), or a
 * search that stopped short, tints the field and gives it a 2 dp border in the error colour. The field's keys go to [onKey] first.
 * Nothing but the field takes focus, so that the keyboard stays where it is.
 */
@Composable
internal fun SearchBar(
    field: TextFieldValue,
    onFieldChange: (TextFieldValue) -> Unit,
    focus: FocusRequester,
    options: SearchOptions,
    onOptions: (SearchOptions) -> Unit,
    invalid: Compiled.Invalid?,
    search: DocumentSearch?,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    onKey: (KeyEvent) -> Boolean,
) {
    val colours = MaterialTheme.colorScheme
    val runeColours = LocalRuneColours.current
    val shape = MaterialTheme.shapes.extraSmall
    val status = search?.status
    val failed = search?.failure != null
    val searching = invalid == null && !failed && status != null && !status.complete
    val canStep = invalid == null && !failed && (status?.found ?: 0L) > 0L
    Row(Modifier.fillMaxSize().padding(start = 8.dp).testTag("search-bar"), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(40.dp)) {
            CompositionLocalProvider(
                LocalTextSelectionColors provides TextSelectionColors(handleColor = colours.primary, backgroundColor = runeColours.selection),
            ) {
                BasicTextField(
                    value = field,
                    onValueChange = onFieldChange,
                    modifier =
                    Modifier
                        .fillMaxSize()
                        .focusRequester(focus)
                        .onPreviewKeyEvent { onKey(it.nativeKeyEvent) }
                        .testTag("search-field"),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colours.onSurface),
                    cursorBrush = SolidColor(colours.primary),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onNext() }),
                    decorationBox = { inner ->
                        Row(
                            Modifier
                                .fillMaxSize()
                                .drawBehind { drawRect(FIELD_LIGHT_EDGE, Offset(0f, size.height), Size(size.width, 1.dp.toPx())) }
                                .clip(shape)
                                .background(colours.surface)
                                .then(if (invalid != null || failed) Modifier.background(runeColours.errorGround) else Modifier)
                                .innerShadow(shape, FIELD_SHADOW)
                                .border(1.dp, runeColours.fieldBorder, shape)
                                .then(if (invalid != null || failed) Modifier.border(2.dp, colours.error, shape) else Modifier)
                                .padding(start = 12.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { inner() }
                            SearchToggle(options.matchCase, "Match Case (Alt+C)", "match-case", { onOptions(options.copy(matchCase = !options.matchCase)) }) {
                                Text("Aa", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = it)
                            }
                            SearchToggle(options.wholeWord, "Whole Word (Alt+W)", "whole-word", { onOptions(options.copy(wholeWord = !options.wholeWord)) }) {
                                WholeWordLabel(it)
                            }
                            SearchToggle(options.regex, "Regular Expression (Alt+R)", "regex", { onOptions(options.copy(regex = !options.regex)) }) {
                                Text(
                                    ".*",
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = monoFamily(),
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 15.sp,
                                    ),
                                    color = it,
                                )
                            }
                        }
                    },
                )
            }
            if (searching && status.length >= SHOWS_PROGRESS) {
                val primary = colours.primary
                val track = runeColours.burnished.copy(alpha = 0.5f)
                val done = status.fraction.toFloat().coerceIn(0f, 1f)
                Canvas(
                    Modifier.align(
                        Alignment.BottomCenter,
                    ).fillMaxWidth().padding(horizontal = 1.dp).padding(bottom = 1.dp).height(3.dp).testTag("search-progress"),
                ) {
                    drawRect(track)
                    drawRect(primary, size = Size(size.width * done, size.height))
                }
            }
        }
        Text(
            searchCount(field.text, invalid, search),
            Modifier.widthIn(min = 72.dp).padding(horizontal = 4.dp).testTag("search-count"),
            style = barTextStyle().copy(fontStyle = if (searching) FontStyle.Italic else FontStyle.Normal),
            color = runeColours.onCloth.copy(alpha = if (searching) 0.8f else 1f),
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
        StampedIconButton(Icons.ArrowUp, "Previous match", canStep, onPrevious, Modifier.focusProperties { canFocus = false }.testTag("previous-match"))
        StampedIconButton(Icons.ArrowDown, "Next match", canStep, onNext, Modifier.focusProperties { canFocus = false }.testTag("next-match"))
        StampedIconButton(Icons.Close, "Close search", enabled = true, onClose, Modifier.focusProperties { canFocus = false }.testTag("close-search"))
    }
}

/**
 * A toggle set into the search field: its label in muted ink, or, while [on], in the primary colour inside a 1 dp box of it on
 * shade. It takes no focus, so that toggling it leaves the keyboard on the field.
 */
@Composable
private fun SearchToggle(on: Boolean, description: String, tag: String, onToggle: () -> Unit, label: @Composable (Color) -> Unit) {
    val colours = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.extraSmall
    Box(
        Modifier
            .padding(end = 3.dp)
            .size(30.dp)
            .then(if (on) Modifier.background(LocalRuneColours.current.shade, shape).border(1.dp, colours.primary, shape) else Modifier)
            .focusProperties { canFocus = false }
            .toggleable(on, interactionSource = null, indication = shadePress(shape), role = Role.Checkbox) { onToggle() }
            .semantics { contentDescription = description }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        label(if (on) colours.primary else colours.onSurfaceVariant)
    }
}

/** Whole Word's label, as VS Code's: `ab` over a bracket. */
@Composable
private fun WholeWordLabel(colour: Color) {
    Text(
        "ab",
        Modifier.drawBehind {
            val stroke = 1.5.dp.toPx()
            val top = size.height * 0.55f
            drawRect(colour, Offset(0f, size.height - stroke), Size(size.width, stroke))
            drawRect(colour, Offset(0f, top), Size(stroke, size.height - top))
            drawRect(colour, Offset(size.width - stroke, top), Size(stroke, size.height - top))
        }.padding(horizontal = 2.dp).padding(bottom = 2.dp),
        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium, lineHeight = 14.sp),
        color = colour,
    )
}
