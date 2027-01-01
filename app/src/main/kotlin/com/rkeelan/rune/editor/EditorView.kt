package com.rkeelan.rune.editor

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextWatcher
import android.text.style.LineHeightSpan
import android.text.style.TabStopSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.ActionMode
import android.view.ContextThemeWrapper
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AnimationUtils
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorBoundsInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Magnifier
import android.widget.OverScroller
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.withClip
import androidx.core.graphics.withTranslation
import com.rkeelan.rune.core.Choice
import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.ImeWindow
import com.rkeelan.rune.core.ImeWindowPolicy
import com.rkeelan.rune.core.LineBreaks
import com.rkeelan.rune.core.ListContinuation
import com.rkeelan.rune.core.ListIndent
import com.rkeelan.rune.core.Mark
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.PageNotReadyException
import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.core.Snippet
import com.rkeelan.rune.core.SnippetDate
import com.rkeelan.rune.core.SnippetMatch
import com.rkeelan.rune.core.SnippetOffer
import com.rkeelan.rune.core.TAB_SPACES
import com.rkeelan.rune.core.Utf8
import com.rkeelan.rune.core.search.Match
import com.rkeelan.rune.documents.DocumentListener
import com.rkeelan.rune.documents.DocumentSearch
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.formatMillis
import com.rkeelan.rune.runeLog
import java.io.IOException
import java.text.BreakIterator
import java.text.NumberFormat
import java.time.Clock
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.withSign

private const val NEWLINE = LineBreaks.LF
private const val CR = LineBreaks.CR

/** The most bytes of a selection the search field starts with. */
private const val MAX_SEARCH_SEED = 1000

/** The most screens the editor scrolls down a long line to find a match it is bringing into view. */
private const val MAX_REVEAL_SCREENS = 64

private const val DIGITS = "0123456789"

/** The size of the editor's text, in sp: Material 3's Body Large, as `design.md` requires. */
const val EDITOR_TEXT_SP = 16f

/**
 * The most bytes Copy and Cut put on the clipboard. Android hands the clipboard's text to the system in one Binder transaction,
 * which is limited to 1 MB and carries the text as UTF-16, two bytes a character, so 256 KB of UTF-8, at most 256 K characters,
 * fits with room to spare. A larger clip fails with TransactionTooLargeException.
 */
private const val MAX_COPY = 256 shl 10

/** The most bytes scanned back from the top of the view for the line starts above it: the most of a line that is highlighted. */
private const val MAX_SCAN_BACK = 64 * 1024

/**
 * The most bytes, and the most lines, of the other side's lines of an overlap laid out, a few screens of text; the rest are counted,
 * so that the main thread never lays out a change of a million lines.
 */
private const val THEIRS_SHOWN = 16 * 1024
private const val THEIRS_LINES = 200

/** The fewest lines highlighted above and below those on screen. */
private const val MIN_HIGHLIGHT_MARGIN = 32

/** How long the cursor's handle stays after a tap shows it, or after a drag of it ends, as `EditText`'s does. */
internal const val CURSOR_HANDLE_MILLIS = 4_000L

/** How far past the edge of the text a handle held there reaches the fastest scroll ([EdgeScroll]). */
private const val EDGE_RAMP_DP = 40f

/** The longest time one step of that scroll covers, so that a frame that comes late does not jump the text. */
private const val MAX_EDGE_STEP_MILLIS = 50L

// The selection handles' magnifier, as the platform's `Widget.Magnifier` style sets `EditText`'s, which apps cannot read.
private const val MAGNIFIER_WIDTH_DP = 100f
private const val MAGNIFIER_HEIGHT_DP = 48f
private const val MAGNIFIER_ZOOM = 1.25f
private const val MAGNIFIER_ELEVATION_DP = 4f
private const val MAGNIFIER_OFFSET_DP = -42f
private const val MAGNIFIER_OVERLAY = 0x0effffff

// What scanning back for a line start finds instead of one.
private const val TOO_FAR = -1L
private const val PAGE_NOT_READY = -2L

/**
 * A laid-out run of the document from [start] until [end]: a whole line, or a segment of a long one. [newline] if it ends in a line
 * break, LF or CR LF, which [end] includes and its text, [decoded], does not; and [startsLine] if it starts a line rather than
 * continuing one, so that only a line's first block is numbered. [spans] are the highlighting it was laid out with, as
 * [Highlights.charSpans] gives them. The pieces of the overlaps that start in it are drawn [above] its text, and those of the
 * overlaps that end in it [below].
 */
private class Block(
    val start: Long,
    val end: Long,
    val decoded: Utf8.Decoded,
    val newline: Boolean,
    val startsLine: Boolean,
    val layout: StaticLayout,
    val spans: IntArray?,
    val above: List<Piece> = emptyList(),
    val below: List<Piece> = emptyList(),
) {
    val textBytes: Int get() = decoded.charToByte.last()

    /** How far below the block's top its text starts, past the pieces drawn above it. */
    val textTop: Int = above.sumOf { it.height }

    val height: Int get() = textTop + layout.height + below.sumOf { it.height }

    /** This block laid out again as [layout], with the highlighting [spans]. */
    fun relaid(layout: StaticLayout, spans: IntArray?) = Block(start, end, decoded, newline, startsLine, layout, spans, above, below)
}

/** What a layout is cached by: its text, and the highlighting it is drawn with. */
private class LayoutKey(val text: String, val spans: IntArray?) {
    override fun equals(other: Any?) = other is LayoutKey && text == other.text && spans.contentEquals(other.spans)

    override fun hashCode() = text.hashCode() * 31 + spans.contentHashCode()
}

/** The colours the editor draws in, from the app's theme. It draws no background: the window's, the paper, shows through it. */
data class EditorColours(
    val text: Int,
    val caret: Int,
    val selection: Int,
    val handle: Int,
    val scrollbar: Int,
    val lineNumber: Int,
    val marginRule: Int,
    val highlight: HighlightColours,
    val overlap: OverlapColours = OverlapColours.DEFAULT,
    val search: SearchColours = SearchColours.DEFAULT,
)

/**
 * The colours of a search's marks: the ground of each [match], and of the [current] one, whose text is [onCurrent]; and the marks
 * beside the scrollbar, each match's [tick] and the current one's [currentTick].
 */
data class SearchColours(val match: Int, val current: Int, val onCurrent: Int, val tick: Int, val currentTick: Int) {
    companion object {
        val DEFAULT = SearchColours(0x52D4A843, 0xB3D4A843.toInt(), Color.BLACK, 0x8C7A5612.toInt(), Color.RED)
    }
}

/**
 * Sets every row of the text it spans [height] pixels high, whatever the faces within it, with [ascent] and [descent], the base
 * face's, centred in the row.
 */
private class RowHeight(val height: Int, ascent: Int, descent: Int) : LineHeightSpan {
    private val top = ascent - (height - (descent - ascent)) / 2
    private val bottom = top + height

    /** The same, as the metrics of a row of empty text, which StaticLayout lays out without asking this span. */
    val metrics =
        Paint.FontMetrics().also {
            it.top = top.toFloat()
            it.ascent = top.toFloat()
            it.descent = bottom.toFloat()
            it.bottom = bottom.toFloat()
        }

    override fun chooseHeight(text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: Paint.FontMetricsInt) {
        fm.top = top
        fm.ascent = top
        fm.descent = bottom
        fm.bottom = bottom
    }
}

/**
 * A text editor for documents of any size. It lays out only the blocks on screen, keeps its scroll position as a [ScrollAnchor]
 * rather than a pixel offset from the top, draws what the page cache holds while the pages it lacks are read in the background,
 * numbers the lines in a gutter at its left once the line breaks before them are known, and gives the keyboard a window of text
 * around the cursor instead of the whole document. It sets the text in [faces].
 */
class EditorView
@JvmOverloads
constructor(context: Context, private val faces: EditorFaces = EditorFaces.SYSTEM) :
    View(context),
    DocumentListener {
    private val metrics = resources.displayMetrics
    private fun dp(value: Float) = value * metrics.density

    private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, metrics)

    private val textPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = faces.face(code = true, bold = false, italic = false)
            textSize = sp(EDITOR_TEXT_SP)
            color = Color.BLACK
        }
    private var rows = rowsFor(code = true)

    /** How high each row of text is. */
    internal val rowHeight: Int get() = rows.height
    private val padding = dp(12f).toInt()
    private val scrollbarWidth = dp(4f)
    private val scrollbarDragWidth = dp(8f)
    private val scrollbarTouchWidth = dp(32f)
    private val thumbHeight = dp(48f).toInt()
    private val handleRadius = dp(10f)
    private val handleTouchRadius = dp(24f)
    private val caretPaint = Paint()
    private val selectionPaint = Paint()
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scrollbarPaint = Paint()
    private val selectionPath = Path()
    private val matchPaint = Paint()
    private val currentMatchPaint = Paint()

    // Draws the current match's text again in its own colour, over a layer that holds only the text.
    private val onCurrentMatchPaint = Paint()
    private val tickPaint = Paint()
    private val currentTickPaint = Paint()

    // The marks beside the scrollbar, as the search last gave them, for the search's [DocumentSearch.changed] and the rows.
    private var ticks = BooleanArray(0)
    private var ticksOf: Pair<Long, Int>? = null
    private var ticksSearch: DocumentSearch? = null

    // The part of the document on screen the search was last told of.
    private var searchShown: Pair<Long, Long>? = null

    /**
     * Called with each key the editor is given, before it acts on it, for the screen's shortcuts, such as Ctrl+F; returns whether
     * it took the key.
     */
    var onShortcut: (KeyEvent) -> Boolean = { false }

    // The gutter of line numbers, at the left of the text, in the text's font and size, with the numbers' right edges aligned and
    // every digit as wide as the others.
    private val numberPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = textPaint.textSize
            textAlign = Paint.Align.RIGHT
            fontFeatureSettings = "'tnum', 'lnum'"
        }
    private var lineNumberColour = Color.GRAY

    /** The face of the labels in an overlap's strip, and of the caption over the other side's lines: Crimson Pro, once set. */
    var labelFace: Typeface = faces.face(code = false, bold = true, italic = false)
        set(value) {
            field = value
            stripAction.typeface = value
            stripCaption.typeface = value
        }
    private val stripLabel =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = faces.face(code = false, bold = false, italic = true)
            textSize = sp(14f)
        }
    private val stripAction =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = labelFace
            textSize = sp(14f)
            letterSpacing = 0.12f
        }
    private val stripCaption =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = labelFace
            textSize = sp(12f)
            letterSpacing = 0.16f
        }
    private val overlapPainter = OverlapPainter(stripLabel, stripAction, stripCaption, dp(9f), dp(3f))
    private val markPaint = Paint()
    private val stripHeight = dp(48f).roundToInt()

    /** The overlap whose strip the previous and next arrows last showed, which is shaded, or none. */
    private var currentOverlap = -1
    private var digitWidth = 0f

    // Between the numbers and the text, holding the margin rule: two lines, the first [ruleOffset] after the numbers' right edge.
    private val gutterGap = dp(16f)
    private val ruleOffset = dp(5f).roundToInt()
    private val ruleWidth = dp(1f).roundToInt().coerceAtLeast(1)
    private val ruleSpacing = dp(2f).roundToInt()
    private val rulePaint = Paint()
    private val numberChars = CharArray(20)

    /** How many digits wide the gutter is, or 0 with no document shown or no line numbers. */
    internal var gutterDigits = 0
        private set

    /**
     * Whether the gutter is as wide as the document's line count needs, rather than as wide as the most lines its bytes could hold,
     * as it is until the line index is complete.
     */
    private var gutterExact = false

    // The number of line breaks before [numberedStart], the offset of a block on screen, or -1 while that is not known. It moves with
    // the first block as blocks pass the top, so that scrolling never counts line breaks again, and holds until an edit before it.
    private var topNewlines = 0L
    private var numberedStart = -1L

    private val imm = context.getSystemService(InputMethodManager::class.java)
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val layoutCache = LruCache<LayoutKey, StaticLayout>(256)
    private val styles = TokenStyles(textPaint.textSize, faces)
    private val scanBuffer = ByteArray(4096)

    // The tab stops a block with a tab is laid out with, [TAB_SPACES] spaces of the text's face apart and reaching past [textWidth],
    // made again when the face or the width changes. StaticLayout puts its own stops every 20 px whatever the text's size, and uses
    // them only past the last stop a span gives.
    private var tabStops: Array<TabStopSpan.Standard> = emptyArray()
    private var tabStep = 0f
    private var tabStopsWidth = 0

    // The version whose highlighting was last asked for, or null to ask again, and how far the view has scrolled since.
    private var highlightAsked: PieceTree? = null
    private var scrolledSinceAsked = 0
    private val scroller = OverScroller(context)
    private var flingY = 0

    // A drag scrolls by whole pixels and carries the fraction of a pixel left over to its next move, so that the text keeps up with
    // the finger. Its first move scrolls by the distance past the touch slop, so the text does not jump when it starts.
    private var dragRemainder = 0f
    private var dragStarted = false

    private var open: OpenDocument? = null
    private val document: Document? get() = open?.document

    /** Whether edits are refused, as they are while no document is shown, and while the one shown is reloading. */
    val readOnly: Boolean get() = open?.isReloading != false

    // The blocks on screen, top to bottom, and how far the first is scrolled above the top of the view. They are a cache of what
    // [anchor] names, and are built again from it whenever they may be stale.
    private val blocks = ArrayDeque<Block>()
    private var scrollPx = 0
    private var anchor = ScrollAnchor(0)

    /** An offset to show at the top once its line has been found, which may need pages not yet read. */
    private var jump: Long? = null

    /** Whether, once [jump] is shown, to scroll up a screen, so that a jump to the end shows a screenful rather than one line. */
    private var jumpShowsScreenAbove = false

    /**
     * The offset of a match the search moved to, which, once [jump] to it is shown, is scrolled to a quarter of the way down the view,
     * wherever it lies in its line. Dropped when a jump elsewhere is shown first.
     */
    private var revealAt: Long? = null

    // The selection in document bytes. [selectionEnd] is the end that moves, and is the cursor when the selection is empty.
    private var selectionStart = 0L
    private var selectionEnd = 0L

    /** Places the keyboard's window and decides when it moves; the dev flavour's launch extras can change it to make the window move more. */
    var windowPolicy = ImeWindowPolicy()
    private var imeWindow = ImeWindow(0)
    internal var imeEditable: Editable = SpannableStringBuilder()
        private set
    private var muteWatcher = false
    private val reported = IntArray(4) { -2 }
    internal var extractedTextToken = -1
    private var lastKeyboardCall = 0L
    private var monitorCursor = false
    private var cursorUpdatePosted = false
    private val screenMatrix = Matrix()
    private val location = IntArray(2)

    /** How many times the keyboard's window has moved, for the debug receiver. */
    var windowMovesMade = 0
        private set

    /** The selection Copy last refused, whose notice the line under the name shows until the selection changes. */
    private var refusedSelection: Pair<Long, Long>? = null

    /** How many times laying out stopped at a page not yet read, for the debug receiver. */
    var pagesNotReady = 0L
        private set

    private var lastToolType = MotionEvent.TOOL_TYPE_FINGER
    private var draggingThumb = false
    private var thumbGrab = 0f

    /** The two ends of a selection, and the cursor's handle, shown while nothing is selected. */
    private enum class Handle { START, END, CURSOR }

    private val selectionHandles = arrayOf(Handle.START, Handle.END)

    private var draggingHandle: Handle? = null

    // Whether the cursor's handle is shown, and the cursor and version it was shown for. Anything that moves the cursor other than
    // the handle's own drag, edits the text, or selects hides it (see [changed]).
    private var cursorHandle = false
    private var cursorHandleAt = 0L
    private var cursorHandleRevision = -1L
    private val hideCursorHandleLater = Runnable { hideCursorHandle() }

    // Where a finger came down on the cursor's handle, and whether it has since moved past the touch slop, which makes it a drag.
    private var cursorHandleDown = 0f to 0f
    private var cursorHandleMoved = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var actionMode: ActionMode? = null

    // The chip offering snippets in place of the trigger before the cursor, and the offers it shows, each with where its trigger
    // starts in document bytes.
    private var snippetChip: ActionMode? = null
    private var chipOffers: List<Pair<Long, SnippetOffer>> = emptyList()

    /** The snippets the editor offers, as Settings keeps them. */
    var snippets: List<Snippet> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            updateSnippetChip()
        }

    /** The clock whose date and time zone a snippet's date uses, or null for the phone's; tests fix it. */
    internal var snippetClock: Clock? = null

    // Keystroke timing: the first keyboard call since the last frame, and when it arrived.
    private var pendingInput: String? = null
    private var pendingInputNanos = 0L
    private var frameCallbackRegistered = false
    private var firstTextFrameLogged = true
    private var shownAt = 0L

    /** Called after each change to the text, the selection, or the document shown. */
    var onChanged: () -> Unit = {}

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    private val gutterWidth: Int get() = if (gutterDigits == 0) 0 else ceil(gutterDigits * digitWidth + gutterGap).toInt()

    /** Where the text starts: after the padding and the gutter. */
    private val textLeft: Int get() = padding + gutterWidth

    private val textWidth: Int get() = maxOf(1, width - 2 * padding - gutterWidth - scrollbarTouchWidth.toInt() / 2)

    /**
     * Shows [document], or nothing, keeping where the editor was in the document it showed before. A document that replaces the
     * one shown, as a reload's new version does, takes its place in the same view.
     */
    fun show(document: OpenDocument?) {
        if (open !== document) revealAt = null
        if (open === document) return
        // A drag of a handle in the document shown ends with it.
        abandonHandleDrag(placeWindow = false)
        val previous = open
        previous?.let {
            it.position = position()
            it.listener = null
        }
        actionMode?.finish()
        hideCursorHandle()
        runDocument = null
        open = document
        document?.listener = this
        // The selection a notice from Copy was about is the previous view's. A reload's new version keeps the notice that says
        // what became of the edits.
        refusedSelection = null
        if (previous?.key != document?.key) document?.clearNotice()
        val code = document?.monospace != false
        textPaint.typeface = faces.face(code, bold = false, italic = false)
        rows = rowsFor(code)
        numberPaint.typeface = textPaint.typeface
        digitWidth = (0..9).maxOf { numberPaint.measureText(DIGITS, it, it + 1) }
        sizeGutter()
        numberedStart = -1
        layoutCache.evictAll()
        theirsLaidOut.clear()
        highlightAsked = null
        val position = document?.position ?: EditorPosition.at(0)
        anchor = position.anchor
        jump = position.jump
        selectionStart = outsideBreak(position.selectionStart)
        selectionEnd = outsideBreak(position.selectionEnd)
        firstTextFrameLogged = document == null
        shownAt = SystemClock.elapsedRealtimeNanos()
        rebuild()
        rebase()
        changed()
    }

    /** Where the editor is now, to return to. */
    override fun position(): EditorPosition = EditorPosition(anchor, selectionStart, selectionEnd, jump)

    /**
     * Whether the lines are numbered in a gutter beside the text. Changing it while a document is shown rewraps the text at its new
     * width, keeping the top row's first character at the top.
     */
    var lineNumbers = true
        set(value) {
            if (field == value) return
            field = value
            sizeGutter()
            rewrap()
            if (document != null) rebuild()
        }

    /**
     * Sizes the gutter for the document shown: wide enough for its line count if that is known, and otherwise for the most lines
     * its bytes could hold, until the count is known (see [fitGutter]). None without line numbers or a document.
     */
    private fun sizeGutter() {
        val doc = document
        // Counts the index has published since the document last took them, as a small file's scan can finish before the editor shows.
        val lineCount = doc?.tree?.let { it.lineCount ?: it.withLineCounts().lineCount }
        gutterDigits = if (doc == null || !lineNumbers) 0 else Gutter.digitsFor(lineCount, doc.length)
        gutterExact = lineCount != null
    }

    /**
     * The rows the text is set in, in [textPaint]'s face: 24 sp high for Markdown and MDX, whose prose holds code a little smaller,
     * and 22 sp for every other file, all in [code]'s face, so that a row is the same height whatever its spans hold.
     */
    private fun rowsFor(code: Boolean): RowHeight {
        val metrics = textPaint.fontMetricsInt
        return RowHeight(sp(if (code) 22f else 24f).roundToInt(), metrics.ascent, metrics.descent)
    }

    fun setColours(colours: EditorColours) {
        textPaint.color = colours.text
        caretPaint.color = colours.caret
        selectionPaint.color = colours.selection
        handlePaint.color = colours.handle
        scrollbarPaint.color = colours.scrollbar
        lineNumberColour = colours.lineNumber
        rulePaint.color = colours.marginRule
        styles.colours = colours.highlight
        overlapPainter.colours = colours.overlap
        matchPaint.color = colours.search.match
        currentMatchPaint.color = colours.search.current
        onCurrentMatchPaint.colorFilter = PorterDuffColorFilter(colours.search.onCurrent, PorterDuff.Mode.SRC_IN)
        tickPaint.color = colours.search.tick
        currentTickPaint.color = colours.search.currentTick
        invalidate()
    }

    // Reading

    /**
     * Runs [block], which reads the document to lay it out, with pages not yet read asked for rather than waited for. A page not
     * yet read, or a read that fails, ends the block early and returns [fallback]; the editor draws what it has so far.
     */
    private inline fun <T> reading(fallback: T, crossinline block: () -> T): T {
        if (open == null) return fallback
        return try {
            PageCache.whileDrawing { block() }
        } catch (_: PageNotReadyException) {
            pagesNotReady++
            fallback
        } catch (e: IOException) {
            open?.onChangedOnDisk("read failed: $e")
            fallback
        }
    }

    override fun onPagesArrived() {
        rebuild()
    }

    /**
     * Lays out again from the document's new source, which holds the same text, so that pages asked for of the old one, which may
     * never arrive, are read from the new one instead. A layout that stops for a page the new source has yet to read, as none of a
     * save's own file's has been, leaves the blocks on screen as they were, since they show the same text; it has asked for the
     * page, whose arrival lays out again.
     */
    override fun onSourceChanged() {
        if (blocks.isEmpty() || jump != null) {
            rebuild()
            return
        }
        val shown = blocks.toList()
        val shownScroll = scrollPx
        val shownAnchor = anchor
        if (rebuild()) return
        blocks.clear()
        blocks.addAll(shown)
        scrollPx = shownScroll
        anchor = shownAnchor
        invalidate()
    }

    override fun onLinesCounted() {
        if (breakFoundIn !== open) lineBreak()
        val first = blocks.firstOrNull() ?: return
        if (numberedStart >= 0) return
        numberTop(first)
        if (numberedStart >= 0) invalidate()
    }

    override fun onLineIndexReady() {
        // The count is known now, unless it waits for a page, whose arrival lays out again and fits the gutter then.
        if (blocks.isNotEmpty()) {
            fitGutter()
            if (numberedStart < 0) numberTop(blocks.first())
        }
        changed()
        // The index gives the document a new version, for which highlighting is asked for again.
        if (blocks.isNotEmpty() && needsHighlighting()) requestHighlighting()
        invalidate()
    }

    override fun onChangedOnDisk() {
        invalidate()
    }

    override fun onMarksChanged() {
        invalidate()
    }

    // Blocks

    private fun layoutFor(text: String, spans: IntArray?): StaticLayout {
        val key = LayoutKey(text, spans)
        return layoutCache.get(key) ?: buildLayout(text, spans).also { layoutCache.put(key, it) }
    }

    private fun buildLayout(text: String, spans: IntArray?): StaticLayout = StaticLayout.Builder
        .obtain(withTabStops(inRows(styles.styled(text, spans))), 0, text.length, textPaint, textWidth)
        .setIncludePad(false)
        // An empty row takes no span, so it is given the rows' metrics this way. Android 14 has no way to, and lays it out at the
        // face's own height.
        .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) setMinimumFontMetrics(rows.metrics) }
        .build()

    /** [text] set in [rows]. */
    private fun inRows(text: SpannableString): SpannableString {
        if (text.isNotEmpty()) text.setSpan(rows, 0, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        return text
    }

    /**
     * [text] with tab stops every [TAB_SPACES] spaces, if it has a tab. Each row's stops are measured from the row's start, so a tab
     * on a wrapped row, or in a segment of a long line, lines up with the rows above it rather than with the line's first row.
     */
    private fun withTabStops(text: SpannableString): SpannableString {
        if (text.indexOf('\t') < 0) return text
        val step = TAB_SPACES * textPaint.measureText(" ")
        val width = textWidth
        if (step != tabStep || width != tabStopsWidth) {
            tabStep = step
            tabStopsWidth = width
            tabStops = Array(ceil(width / step).toInt() + 1) { TabStopSpan.Standard(((it + 1) * step).roundToInt()) }
        }
        for (stop in tabStops) text.setSpan(stop, 0, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        return text
    }

    private fun makeBlock(start: Long, end: Long, bytes: ByteArray, from: Int, to: Int, newline: Boolean, startsLine: Boolean): Block {
        val decoded = Utf8.decode(bytes, from, to)
        val spans = open?.highlights()?.charSpans(start, decoded)
        val layout = layoutFor(decoded.text, spans)
        val overlaps = document?.overlaps?.open
        if (overlaps.isNullOrEmpty()) return Block(start, end, decoded, newline, startsLine, layout, spans)
        // The last block of a document whose last line has no newline ends where the document does.
        val last = end == document!!.length && !newline
        val above = ArrayList<Piece>()
        val below = ArrayList<Piece>()
        for (o in overlaps) {
            if (o.start == o.end) {
                // An empty overlap's strip and the other side's lines go where its lines would be.
                when {
                    o.start >= start && (o.start < end || start == end) -> above += listOf(strip(o.number), theirs(o))
                    last && o.start == end -> below += listOf(strip(o.number), theirs(o))
                }
                continue
            }
            if (o.start >= start && (o.start < end || start == end)) above += strip(o.number)
            if (o.end > start && o.end <= end) below += theirs(o)
        }
        return Block(start, end, decoded, newline, startsLine, layout, spans, above, below)
    }

    private fun strip(number: Int) = Strip(number, stripHeight)

    /**
     * The other side's lines of [overlap], each laid out as a line of the text is, in plain text, from the add buffer, which holds
     * them, and split as a line longer than [Blocks.MAX_BLOCK] is. They are laid out once, and kept until the text's width changes,
     * so that editing and scrolling lay out none of them again. Only the first [THEIRS_SHOWN] bytes and [THEIRS_LINES] lines are
     * laid out, and the rest are counted beneath them, so that a change of a million lines lays out no more than a few screens.
     */
    private fun theirs(overlap: com.rkeelan.rune.core.Overlap): Theirs {
        val key = Triple(overlap.number, overlap.theirsStart, overlap.theirsLength)
        theirsLaidOut[key]?.let { return it }
        val add = document!!.buffers.add
        val bytes = ByteArray(minOf(overlap.theirsLength, THEIRS_SHOWN.toLong()).toInt())
        add.read(overlap.theirsStart, bytes, 0, bytes.size)
        // Whole lines, unless the first is longer than all that is shown.
        var shown = bytes.size
        if (shown < overlap.theirsLength) {
            val newline = bytes.lastIndexOf(NEWLINE)
            if (newline >= 0) shown = newline + 1
        }
        val lines = ArrayList<StaticLayout>()
        val text = StringBuilder()
        val starts = ArrayList<Int>()
        var from = 0
        while (from < shown && lines.size < THEIRS_LINES) {
            val newline = (from until shown).firstOrNull { bytes[it] == NEWLINE } ?: shown
            val end = if (newline > from && bytes[newline - 1] == '\r'.code.toByte()) newline - 1 else newline
            // A line too long to lay out whole goes in segments, as the text's does.
            var start = from
            do {
                val cut = if (end - start > Blocks.MAX_BLOCK) Blocks.cut(bytes.copyOfRange(start, end), Blocks.MAX_BLOCK) else end - start
                val segment = String(bytes, start, cut, Charsets.UTF_8)
                starts += text.length
                text.append(segment)
                lines += buildLayout(segment, null)
                theirsLayoutsBuilt++
                start += cut
            } while (start < end)
            if (newline < shown) text.append('\n')
            from = newline + 1
        }
        shown = minOf(shown, from)
        val rest = overlap.theirsLength - shown
        val more =
            if (rest <= 0) {
                null
            } else {
                val endsLine = add.countNewlines(overlap.theirsStart + overlap.theirsLength - 1, overlap.theirsStart + overlap.theirsLength) == 1L
                val count = add.countNewlines(overlap.theirsStart + shown, overlap.theirsStart + overlap.theirsLength) + if (endsLine) 0 else 1
                "${NumberFormat.getIntegerInstance().format(count)} more ${if (count == 1L) "line" else "lines"} not shown"
            }
        val where = open?.file?.changedWhere ?: "on disk"
        val caption = (if (lines.isEmpty()) "Deleted $where" else where.replaceFirstChar { it.uppercase() }).uppercase(Locale.ROOT)
        val captionHeight = sp(21f).roundToInt()
        val pad = dp(2f).roundToInt()
        return Theirs(overlap.number, caption, lines, pad, captionHeight, dp(6f).roundToInt(), more, text.toString(), starts.toIntArray())
            .also { theirsLaidOut[key] = it }
    }

    // The other side's lines laid out, by overlap, until the text's width changes.
    private val theirsLaidOut = HashMap<Triple<Int, Long, Long>, Theirs>()

    /** How many lines of the other side's are laid out, for tests. */
    internal val theirsLinesLaidOut: Int get() = theirsLaidOut.values.sumOf { it.lines.size }

    /** How many times a line of the other side's has been laid out, for tests. */
    internal var theirsLayoutsBuilt = 0
        private set

    /**
     * The block that starts at [start]: up to and including the next line break, or a segment of a longer line. [startsLine] if
     * [start] is a line's start rather than within a line too long to lay out whole.
     */
    private fun blockAt(start: Long, startsLine: Boolean): Block? {
        val tree = document!!.tree
        val length = tree.length
        if (start > length) return null
        if (start == length) {
            // The empty last line after a final newline, or of an empty document.
            if (length > 0 && tree.byteAt(length - 1) != NEWLINE) return null
            return makeBlock(start, start, ByteArray(0), 0, 0, false, startsLine)
        }
        // Two bytes more than a block holds, so that a line of exactly [Blocks.MAX_BLOCK] bytes is read with its CR LF and laid out
        // whole, as one ending in LF is, rather than leaving a segment of its CR.
        val n = minOf(Blocks.MAX_BLOCK + 2L, length - start).toInt()
        val bytes = tree.bytes(start, n)
        val newline = bytes.indexOf(NEWLINE)
        if (newline >= 0) {
            val textEnd = if (newline > 0 && bytes[newline - 1] == CR) newline - 1 else newline
            if (textEnd <= Blocks.MAX_BLOCK) return makeBlock(start, start + newline + 1, bytes, 0, textEnd, true, startsLine)
        }
        if (start + n == length && n <= Blocks.MAX_BLOCK) return makeBlock(start, length, bytes, 0, n, false, startsLine)
        val cut = Blocks.cut(bytes, Blocks.MAX_BLOCK)
        return makeBlock(start, start + cut, bytes, 0, cut, false, startsLine)
    }

    /** Whether [start] is a line's start, or false if the page that tells has not been read, which is then asked for. */
    private fun startsLine(start: Long): Boolean = start == 0L || reading(false) { document!!.tree.byteAt(start - 1) == NEWLINE }

    /** The block that ends at [end], which is greater than zero. */
    private fun blockBefore(end: Long): Block {
        val tree = document!!.tree
        // Two bytes more than a block holds, as [blockAt] reads.
        val lookback = minOf(end, Blocks.MAX_BLOCK + 2L).toInt()
        val base = end - lookback
        val bytes = tree.bytes(base, lookback)
        val newline = bytes[lookback - 1] == NEWLINE
        var textEnd = if (newline) lookback - 1 else lookback
        if (newline && textEnd > 0 && bytes[textEnd - 1] == CR) textEnd--
        var i = textEnd - 1
        while (i >= 0 && bytes[i] != NEWLINE) i--
        var from =
            when {
                i >= 0 -> i + 1
                base == 0L -> 0
                else -> maxOf(0, textEnd - Blocks.MAX_BLOCK)
            }
        while (from < textEnd && Utf8.isContinuation(bytes[from])) from++
        // A line's start if a newline read comes before it. Without one, a block that starts the bytes read, as a line of exactly
        // [Blocks.MAX_BLOCK] bytes does, is a line's start if the byte before them is a newline or there is none; any other block is
        // a segment of a line too long to lay out whole.
        val atLineStart = i >= 0 || (from == 0 && startsLine(base))
        return makeBlock(base + from, end, bytes, from, textEnd, newline, atLineStart)
    }

    private fun isFinal(block: Block) = block.end == document!!.tree.length && !block.newline

    /** Where to start laying out to show [offset]: its line's start, or [offset] itself within a line too long to scan back over. */
    private fun lineStartFor(offset: Long): Long {
        val tree = document!!.tree
        val limit = offset - Blocks.MAX_BLOCK
        val newline = tree.lastIndexOf(NEWLINE, offset, maxOf(0, limit))
        if (newline >= 0) return newline + 1
        if (limit <= 0) return 0
        var start = offset
        while (start > 0 && start < tree.length && Utf8.isContinuation(tree.byteAt(start))) start--
        return start
    }

    /**
     * Lays out the blocks that [anchor] (or [jump]) puts on screen, from scratch, and returns whether it laid out all it could
     * without stopping for a page not yet read.
     */
    private fun rebuild(): Boolean {
        blocks.clear()
        val doc = document
        // A selection in the other side's lines goes with them, once their overlap is settled.
        theirsSelection?.let { selection -> if (doc?.overlaps?.open?.none { it.number == selection.number } != false) theirsSelection = null }
        if (width == 0 || doc == null) {
            invalidate()
            return true
        }
        val whole = reading(false) {
            val jumped = jump != null
            // A jump elsewhere drops the match sought.
            if (jumped && jump != revealAt) revealAt = null
            jump?.let { offset ->
                anchor = ScrollAnchor(lineStartFor(offset.coerceIn(0, doc.length)))
                jump = null
                highlightAsked = null
            }
            val start = anchor.start.coerceIn(0, doc.length)
            val first = blockAt(start, startsLine(start)) ?: blockBefore(start)
            blocks.addLast(first)
            scrollPx = Blocks.scrollPx(anchor, first.layout.lineCount) { first.textTop + first.layout.getLineTop(it) }
            // A jump to a line shows the strip above it, if it has one.
            if (jumped && anchor.row == 0 && anchor.pixel == 0) scrollPx -= first.textTop
            fill()
            if (jumpShowsScreenAbove) {
                jumpShowsScreenAbove = false
                scrollPx -= height - 2 * rowHeight
                fill()
            }
            // The match sought, in whatever row of its line, a quarter of the way down: the jump showed the start of its line, or of
            // the block of a long line that holds it, so it is at most a few screens below.
            revealAt?.let { reveal ->
                var caret = caretAt(reveal)
                var screens = 0
                while (caret == null && screens++ < MAX_REVEAL_SCREENS && blocks.last().end <= reveal) {
                    scrollPx += height
                    fill()
                    caret = caretAt(reveal)
                }
                caret?.let {
                    scrollPx += it.top - height / 4
                    fill()
                }
                revealAt = null
            }
            true
        }
        afterLayout()
        return whole
    }

    /** Adds and drops blocks so that they cover the view, and keeps [scrollPx] within the first block. Reads pages. */
    private fun fill() {
        if (blocks.isEmpty()) return
        while (scrollPx < 0) {
            if (!addBlockAbove()) {
                scrollPx = 0
                break
            }
        }
        var total = blocks.sumOf { it.height }
        while (total - scrollPx < height) total += addBlockBelow() ?: break
        dropHidden()
    }

    /** Adds the block before the first, keeping the text where it is, and returns false at the document's start. Reads pages. */
    private fun addBlockAbove(): Boolean {
        val first = blocks.first()
        if (first.start == 0L) return false
        val block = blockBefore(first.start)
        if (numberedStart == first.start) {
            if (block.newline) topNewlines--
            numberedStart = block.start
        }
        blocks.addFirst(block)
        scrollPx += block.height
        return true
    }

    /** Adds the block after the last and returns its height, or null at the document's end. Reads pages. */
    private fun addBlockBelow(): Int? {
        val last = blocks.last()
        if (isFinal(last)) return null
        val next = blockAt(last.end, last.newline) ?: return null
        blocks.addLast(next)
        return next.height
    }

    /** How many pixels of text are laid out past the bottom of the view, if [down], or above its top. */
    private fun laidOutPast(down: Boolean): Int = if (down) blocks.sumOf { it.height } - scrollPx - height else scrollPx

    /**
     * Lays out blocks past the bottom of the view, if [down], or above its top, until [px] pixels are laid out there or the
     * document ends, so that scrolling that far that way shows text. Reads pages.
     */
    private fun layOutPast(down: Boolean, px: Int) {
        if (blocks.isEmpty()) return
        if (down) {
            while (laidOutPast(true) < px) addBlockBelow() ?: break
        } else {
            while (scrollPx < px) if (!addBlockAbove()) break
        }
    }

    private fun dropHidden() {
        var total = blocks.sumOf { it.height }
        while (blocks.size > 1 && scrollPx >= blocks.first().height) {
            val first = blocks.removeFirst()
            if (numberedStart == first.start) {
                if (first.newline) topNewlines++
                numberedStart = first.end
            }
            scrollPx -= first.height
            total -= first.height
        }
        // Scrolling stops with the last line at the top of the view.
        if (blocks.size == 1 && isFinal(blocks.first())) scrollPx = minOf(scrollPx, maxOf(0, blocks.first().height - rowHeight))
        while (blocks.size > 1 && total - blocks.last().height - scrollPx >= height) total -= blocks.removeLast().height
    }

    /**
     * Records the anchor of what is on screen, finds the number of its first line and fits the gutter to the numbers, asks for its
     * highlighting if it needs it, and logs the first frame of text.
     */
    private fun afterLayout() {
        val first = blocks.firstOrNull()
        if (first != null) {
            anchor = Blocks.anchor(first.start, first.layout.lineCount, scrollPx) { first.textTop + first.layout.getLineTop(it) }
            numberTop(first)
            // So that a line break typed before the index can tell still takes the document's.
            if (breakFoundIn !== open) lineBreak()
            // Fitting the gutter lays the text out again, which comes back here.
            if (fitGutter()) return
            if (needsHighlighting()) requestHighlighting()
            if (!firstTextFrameLogged) {
                firstTextFrameLogged = true
                // Timed from the request to open the file the first time the document is shown, and from [show] after that.
                val opening = open?.openedAt ?: 0L
                open?.openedAt = 0L
                val from = if (opening != 0L) opening else shownAt
                val since = if (opening != 0L) "opening" else "showing"
                viewTreeObserver.registerFrameCommitCallback {
                    runeLog("editor first text frame ${formatMillis(SystemClock.elapsedRealtimeNanos() - from)} after $since")
                }
            }
        }
        if (monitorCursor) postCursorAnchorInfo()
        tellSearchShown()
        invalidate()
    }

    fun scrollByPixels(dy: Int) {
        if (document == null || blocks.isEmpty()) return
        val before = anchor
        scrollPx += dy
        scrolledSinceAsked = (scrolledSinceAsked + abs(dy)).coerceAtMost(Int.MAX_VALUE / 2)
        reading(Unit) { fill() }
        dropHidden()
        afterLayout()
        // A step that moves nothing has met the start or end of the document, which ends a fling.
        if (dy != 0 && anchor == before) scroller.forceFinished(true)
    }

    /** Shows the part of the document at [fraction] of the way through by bytes, as dragging the scrollbar's thumb does. */
    fun jumpTo(fraction: Double) {
        val doc = document ?: return
        jump = Scrollbar.offsetAt(fraction, doc.length)
        jumpShowsScreenAbove = fraction >= 1.0
        rebuild()
    }

    /** Shows byte [offset] at the top, and puts the cursor there. */
    fun jumpToOffset(offset: Long) {
        val doc = document ?: return
        val target = offset.coerceIn(0, doc.length)
        jump = target
        rebuild()
        moveCursor(target, extend = false)
    }

    fun goToStart() = jumpToOffset(0)

    /** Shows byte [start] at the top and selects up to [end], or puts the cursor at [start] if they are the same. */
    fun showSelected(start: Long, end: Long) {
        val doc = document ?: return
        val from = start.coerceIn(0, doc.length)
        jump = from
        rebuild()
        selectionStart = outsideBreak(from)
        selectionEnd = outsideBreak(end.coerceIn(from, doc.length))
        BaseInputConnection.removeComposingSpans(imeEditable)
        afterChange(setEditableSelection())
    }

    fun goToEnd() {
        val doc = document ?: return
        jump = doc.length
        jumpShowsScreenAbove = true
        rebuild()
        moveCursor(doc.length, extend = false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) rewrap()
        if (document != null) {
            rebuild()
            // The keyboard opening shortens the view; the text stays where it was unless that hides the cursor.
            if (h < oldh && hasFocus()) ensureCursorVisible()
        }
    }

    /**
     * Readies the text to be laid out again at a new width, keeping the top row's first character at the top, as far off the top
     * as it was, so that the text stays where it was.
     */
    private fun rewrap() {
        val first = blocks.firstOrNull()
        if (first != null) {
            val layout = first.layout
            val row = layout.getLineForVertical((scrollPx - first.textTop).coerceAtLeast(0))
            val char = layout.getLineStart(row)
            val pixel = (scrollPx - first.textTop - layout.getLineTop(row)).coerceIn(0, maxOf(0, layout.getLineBottom(row) - layout.getLineTop(row) - 1))
            layoutCache.evictAll()
            theirsLaidOut.clear()
            val relaid = layoutFor(first.decoded.text, first.spans)
            val newRow = relaid.getLineForOffset(char)
            anchor = ScrollAnchor(first.start, newRow, pixel)
        } else {
            layoutCache.evictAll()
            theirsLaidOut.clear()
        }
    }

    // Line numbers

    /**
     * Finds the number of line breaks before [first], the first block on screen, unless it is known already. It stays unknown
     * while the line index has not reached the block, or counting needs a page not yet read, which is then asked for.
     */
    private fun numberTop(first: Block) {
        if (numberedStart == first.start) return
        val tree = document?.tree ?: return
        val newlines = reading(null) { tree.knownLineOf(first.start) }
        if (newlines == null) {
            numberedStart = -1
            return
        }
        topNewlines = newlines
        numberedStart = first.start
    }

    /** The zero-based line the first block on screen is in, or -1 if that is not known. */
    private val topLine: Long get() = if (numberedStart >= 0 && numberedStart == blocks.firstOrNull()?.start) topNewlines else -1

    /** The zero-based line of the block on screen that holds [offset], or -1 if none does or the lines on screen are not numbered. */
    private fun lineOnScreen(offset: Long): Long {
        var line = topLine
        if (line < 0) return -1
        for (block in blocks) {
            if (contains(block, offset)) return line
            if (block.newline) line++
        }
        return -1
    }

    /** The number of the last line on screen, or 0 if the lines on screen are not numbered. */
    private fun lastNumberOnScreen(): Long {
        var line = topLine
        if (line < 0) return 0
        for (i in 0 until blocks.size - 1) if (blocks[i].newline) line++
        return line + 1
    }

    /**
     * Fits the gutter to the line numbers, and returns whether that changed its width, having laid the text out again at the new
     * one. Sized by the most lines the document's bytes could hold while its line count is not known, it narrows, once, to the
     * count when that is known; and it widens whenever an edit adds a line whose number needs another digit. It never narrows
     * otherwise, so that nothing moves as lines are deleted.
     */
    private fun fitGutter(): Boolean {
        if (gutterDigits == 0) return false
        val count = document?.tree?.lineCount
        val digits =
            if (!gutterExact && count != null) {
                gutterExact = true
                Gutter.digitsFor(count)
            } else {
                maxOf(gutterDigits, Gutter.digitsFor(maxOf(count ?: 0, lastNumberOnScreen())))
            }
        if (digits == gutterDigits) return false
        runeLog("gutter ${if (digits < gutterDigits) "narrowed" else "widened"} from $gutterDigits to $digits digits")
        gutterDigits = digits
        rewrap()
        rebuild()
        return true
    }

    private fun drawNumber(canvas: Canvas, line: Long, baseline: Int, current: Boolean) {
        val from = Gutter.format(line + 1, numberChars)
        numberPaint.color = if (current) textPaint.color else lineNumberColour
        canvas.drawText(numberChars, from, numberChars.size - from, padding + gutterDigits * digitWidth, baseline.toFloat(), numberPaint)
    }

    // Highlighting

    /** The lines highlighted above and below those on screen: a screenful of rows, which is at least a screenful of lines. */
    private val highlightMargin: Int get() = maxOf(MIN_HIGHLIGHT_MARGIN, height / maxOf(1, rowHeight))

    /**
     * Whether to ask for the highlighting of the lines on screen: the version has changed since it was last asked for, the view
     * has jumped, or it has scrolled half a margin of rows, and so at most half a margin of lines, towards the edge of what was
     * asked for.
     */
    private fun needsHighlighting(): Boolean {
        val open = open ?: return false
        return open.highlighted && (highlightAsked !== open.document.tree || scrolledSinceAsked > highlightMargin / 2 * rowHeight)
    }

    /** Asks for the lines on screen to be highlighted, with a margin above and below. Reads pages, through [reading]. */
    private fun requestHighlighting() {
        val open = open ?: return
        val tree = open.document.tree
        val margin = highlightMargin
        val above = reading(PAGE_NOT_READY) { lineStartAbove(tree, blocks.first().start, margin) }
        // Asked for again once the page arrives and the view is laid out again.
        if (above == PAGE_NOT_READY) return
        highlightAsked = tree
        scrolledSinceAsked = 0
        // A top line that starts further back than a line is highlighted for is drawn plain, so the lines after it are asked for.
        val start = if (above == TOO_FAR) blocks.firstOrNull { it.newline }?.end ?: return else above
        open.requestHighlighting(start, 2 * margin + 1 + blocks.count { it.newline }) {
            if (this.open === open) onHighlighted()
        }
    }

    /**
     * The start of the line [lines] lines above the one holding [offset], or of a nearer one if the document starts first or
     * [MAX_SCAN_BACK] bytes have been scanned. [TOO_FAR] if the line holding [offset] starts further back than that. Reads pages.
     */
    private fun lineStartAbove(tree: PieceTree, offset: Long, lines: Int): Long {
        val limit = maxOf(0, offset - MAX_SCAN_BACK)
        var end = offset
        var found = TOO_FAR
        var above = -1
        while (end > limit) {
            val n = minOf(scanBuffer.size.toLong(), end - limit).toInt()
            tree.read(end - n, scanBuffer, 0, n)
            for (i in n - 1 downTo 0) {
                if (scanBuffer[i] != NEWLINE) continue
                found = end - n + i + 1
                if (++above == lines) return found
            }
            end -= n
        }
        return if (limit == 0L) 0 else found
    }

    /**
     * Lays out again the blocks on screen whose highlighting has changed, keeping the text where it was, once highlighting has
     * arrived. A result dropped because the version has changed since it was asked for, by a change the view did not lay out
     * after, such as the line index's, leaves the request to be made again.
     */
    private fun onHighlighted() {
        if (blocks.isEmpty()) return
        val highlights = open?.highlights()
        var changed = false
        if (highlights != null) {
            for (i in blocks.indices) {
                val block = blocks[i]
                val spans = highlights.charSpans(block.start, block.decoded)
                if (spans.contentEquals(block.spans)) continue
                blocks[i] = block.relaid(layoutFor(block.decoded.text, spans), spans)
                changed = true
            }
        }
        if (!changed) {
            if (needsHighlighting()) requestHighlighting()
            return
        }
        // A line set partly in the monospaced font can wrap differently, so the top row is found again in the new layout.
        val first = blocks.first()
        scrollPx = Blocks.scrollPx(anchor, first.layout.lineCount) { first.textTop + first.layout.getLineTop(it) }
        reading(Unit) { fill() }
        dropHidden()
        afterLayout()
    }

    // Drawing

    private fun contains(block: Block, offset: Long): Boolean {
        val textEnd = block.start + block.textBytes
        return offset >= block.start && (offset < textEnd || (offset == textEnd && (block.newline || isFinal(block))))
    }

    override fun onDraw(canvas: Canvas) {
        // Compose's host does not clip this view, so a block partly above the top would paint over the screen's other content.
        canvas.clipRect(0, 0, width, height)
        val doc = document ?: return
        val selMin = minOf(selectionStart, selectionEnd)
        val selMax = maxOf(selectionStart, selectionEnd)
        // The line numbers, while they are known, with the cursor's line in the text's colour while it has focus.
        var line = if (gutterDigits > 0) topLine else -1
        val cursorLine = if (line >= 0 && hasFocus()) lineOnScreen(selectionEnd) else -1
        val overlaps = doc.overlaps
        // The search's matches on screen, which it holds in memory, so that drawing them reads nothing.
        val search = open?.search
        val matches = if (search != null && blocks.isNotEmpty()) search.matchesIn(blocks.first().start, blocks.last().end) else emptyList()
        val current = search?.current
        var top = -scrollPx
        for (block in blocks) {
            if (top >= height) break
            var pieceTop = top
            for (piece in block.above) {
                drawPiece(canvas, piece, pieceTop)
                pieceTop += piece.height
            }
            val y = top + block.textTop
            drawOverlapGrounds(canvas, overlaps, block, y)
            if (line >= 0) {
                if (block.startsLine) drawNumber(canvas, line, y + block.layout.getLineBaseline(0), line == cursorLine)
                if (block.newline) line++
            }
            canvas.withTranslation(textLeft.toFloat(), y.toFloat()) {
                if (matches.isNotEmpty() || current != null) drawMatches(this, block, matches, current)
                if (selMin != selMax && selMax > block.start && selMin <= block.start + block.textBytes) {
                    val from = block.decoded.charAt((maxOf(selMin, block.start) - block.start).toInt())
                    val to = block.decoded.charAt((minOf(selMax, block.start + block.textBytes) - block.start).toInt())
                    selectionPath.reset()
                    block.layout.getSelectionPath(from, to, selectionPath)
                    drawPath(selectionPath, selectionPaint)
                }
                block.layout.draw(this)
                if (current != null) drawCurrentMatchText(this, block, current)
                if (selMin == selMax && hasFocus() && theirsSelection == null && contains(block, selectionEnd)) {
                    val ch = block.decoded.charAt((selectionEnd - block.start).toInt())
                    val line = block.layout.getLineForOffset(ch)
                    val x = block.layout.getPrimaryHorizontal(ch)
                    drawRect(x - dp(1f), block.layout.getLineTop(line).toFloat(), x + dp(1f), block.layout.getLineBottom(line).toFloat(), caretPaint)
                }
                if (selMin != selMax) {
                    drawHandle(this, block, selMin)
                    drawHandle(this, block, selMax)
                }
            }
            pieceTop = y + block.layout.height
            for (piece in block.below) {
                drawPiece(canvas, piece, pieceTop)
                pieceTop += piece.height
            }
            top += block.height
        }
        if (theirsSelection?.let { it.start != it.end } == true) {
            for (handle in selectionHandles) {
                val caret = handleCaret(handle) ?: continue
                drawHandle(canvas, caret.x, caret.bottom.toFloat())
            }
        }
        // After the blocks, so that the text below the cursor's row never covers it.
        cursorHandleCaret()?.let { drawHandle(canvas, it.x, it.bottom.toFloat()) }
        // Over the pieces, which run the width of the view, as the rule runs over the text's.
        drawMarginRule(canvas)
        drawScrollbar(canvas)
        drawTicks(canvas)
        refreshMagnifier()
    }

    private fun drawPiece(canvas: Canvas, piece: Piece, top: Int) {
        when (piece) {
            is Strip -> overlapPainter.drawStrip(canvas, piece, top.toFloat(), width, textLeft.toFloat(), stripEnd, piece.number == currentOverlap)

            is Theirs -> {
                val selected = theirsSelection?.takeIf { it.number == piece.number && it.start != it.end }
                val range = selected?.let { minOf(it.start, it.end) until maxOf(it.start, it.end) }
                overlapPainter.drawTheirs(canvas, piece, top.toFloat(), width, textLeft.toFloat(), range, selectionPaint)
            }
        }
    }

    /** How far from the view's right the strip's actions end, clear of the scrollbar. */
    private val stripEnd: Float get() = dp(4f)

    /**
     * The ground and bar of [block]'s text, at [y], where it is among the user's lines of an open overlap, and the bar at the
     * screen's edge where a merge brought it in or an overlap was settled on it.
     */
    private fun drawOverlapGrounds(canvas: Canvas, overlaps: com.rkeelan.rune.core.Overlaps, block: Block, y: Int) {
        if (overlaps.isEmpty) return
        val bottom = (y + block.layout.height).toFloat()
        val colours = overlapPainter.colours
        if (overlaps.open.any { it.start < it.end && it.start < block.end && it.end > block.start }) {
            markPaint.color = colours.yours
            canvas.drawRect(0f, y.toFloat(), width.toFloat(), bottom, markPaint)
            markPaint.color = colours.yoursBar
            canvas.drawRect(0f, y.toFloat(), dp(3f), bottom, markPaint)
        }
        val mark = overlaps.marks.firstOrNull { it.start < it.end && it.start < block.end && it.end > block.start } ?: return
        markPaint.color = if (mark.kind == Mark.Kind.MERGED) colours.merged else colours.resolved
        canvas.drawRect(dp(2f), y + dp(3f), dp(5f), bottom - dp(3f), markPaint)
    }

    /** Two vertical lines between the line numbers and the text, the full height of the view, which stay as the text scrolls. */
    private fun drawMarginRule(canvas: Canvas) {
        if (gutterDigits == 0) return
        var left = (padding + gutterDigits * digitWidth).roundToInt() + ruleOffset
        repeat(2) {
            canvas.drawRect(left.toFloat(), 0f, (left + ruleWidth).toFloat(), height.toFloat(), rulePaint)
            left += ruleWidth + ruleSpacing
        }
    }

    private fun drawHandle(canvas: Canvas, block: Block, offset: Long) {
        if (!contains(block, offset)) return
        val ch = block.decoded.charAt((offset - block.start).toInt())
        val line = block.layout.getLineForOffset(ch)
        drawHandle(canvas, block.layout.getPrimaryHorizontal(ch), block.layout.getLineBottom(line).toFloat())
    }

    /** A handle under the row whose bottom is at [bottom], at [x]: a stem down from the row, ending in a disc. */
    private fun drawHandle(canvas: Canvas, x: Float, bottom: Float) {
        canvas.drawRect(x - dp(1f), bottom, x + dp(1f), bottom + handleRadius, handlePaint)
        canvas.drawCircle(x, bottom + 2 * handleRadius, handleRadius, handlePaint)
    }

    /** Whether the document is longer than the view shows, so that the scrollbar is worth showing. */
    private fun scrollable(): Boolean {
        val first = blocks.firstOrNull() ?: return true
        return first.start > 0 || scrollPx > 0 || blocks.last().end < document!!.tree.length || blocks.sumOf { it.height } > height
    }

    private fun thumbTop(): Float {
        val doc = document ?: return 0f
        val top = blocks.firstOrNull()?.start ?: anchor.start
        return Scrollbar.thumbTop(Scrollbar.fraction(top, doc.length), height, thumbHeight).toFloat()
    }

    private fun drawScrollbar(canvas: Canvas) {
        if (!draggingThumb && !scrollable()) return
        val top = thumbTop()
        val w = if (draggingThumb) scrollbarDragWidth else scrollbarWidth
        canvas.drawRect(width - w - dp(2f), top, width - dp(2f), top + thumbHeight, scrollbarPaint)
    }

    // Search

    /** The chars of [block] from [start] until [end], clamped to its text, or null if they do not meet it. */
    private fun charsIn(block: Block, start: Long, end: Long): Pair<Int, Int>? {
        val blockEnd = block.start + block.textBytes
        if (end <= block.start || start >= blockEnd) return null
        val from = block.decoded.charAt((maxOf(start, block.start) - block.start).toInt())
        val to = block.decoded.charAt((minOf(end, blockEnd) - block.start).toInt())
        return if (from < to) from to to else null
    }

    /** Draws the grounds of the search's [matches] in [block], and of the [current] one, in the block's coordinates. */
    private fun drawMatches(canvas: Canvas, block: Block, matches: List<Match>, current: Match?) {
        for (match in matches) {
            if (match == current) continue
            val (from, to) = charsIn(block, match.start, match.end) ?: continue
            selectionPath.reset()
            block.layout.getSelectionPath(from, to, selectionPath)
            canvas.drawPath(selectionPath, matchPaint)
        }
        if (current == null) return
        val (from, to) = charsIn(block, current.start, current.end) ?: return
        selectionPath.reset()
        block.layout.getSelectionPath(from, to, selectionPath)
        canvas.drawPath(selectionPath, currentMatchPaint)
    }

    // Draws the text of the [current] match in [block] again, in its own colour: the layout is drawn into a layer clipped to the
    // match, whose pixels the paint's filter turns that colour, keeping their coverage, so that the glyphs keep their edges.
    private val matchBounds = RectF()

    private fun drawCurrentMatchText(canvas: Canvas, block: Block, current: Match) {
        val (from, to) = charsIn(block, current.start, current.end) ?: return
        selectionPath.reset()
        block.layout.getSelectionPath(from, to, selectionPath)
        selectionPath.computeBounds(matchBounds, true)
        canvas.withClip(selectionPath) {
            val layer = saveLayer(matchBounds, onCurrentMatchPaint)
            block.layout.draw(this)
            restoreToCount(layer)
        }
    }

    /**
     * Draws the marks beside the scrollbar that show where the search's matches are, by byte offset as the scrollbar measures, along
     * the thumb's track, and the current match's over them.
     */
    private fun drawTicks(canvas: Canvas) {
        val search = open?.search ?: return
        val length = document?.length ?: return
        if (length == 0L) return
        val trackTop = thumbHeight / 2f
        val track = height - thumbHeight.toFloat()
        val pitch = dp(2f)
        val rows = maxOf(1, (track / pitch).toInt())
        val key = search.changed to rows
        if (ticksSearch !== search || ticksOf != key) {
            ticks = search.ticks(rows)
            ticksOf = key
            ticksSearch = search
        }
        val right = width - dp(1f)
        for (row in ticks.indices) {
            if (!ticks[row]) continue
            val y = trackTop + row * track / rows
            canvas.drawRect(right - dp(5f), y, right, y + dp(2f), tickPaint)
        }
        val current = search.current ?: return
        val y = trackTop + (current.start.toDouble() / length * track).toFloat()
        canvas.drawRect(width - dp(6f), y - dp(0.5f), width.toFloat(), y + dp(2.5f), currentTickPaint)
    }

    /** Tells the search what is on screen, to search there first. */
    private fun tellSearchShown() {
        val search = open?.search ?: return
        val first = blocks.firstOrNull() ?: return
        val shown = first.start to blocks.last().end
        if (shown == searchShown && searchShownTo === search) return
        searchShown = shown
        searchShownTo = search
        search.show(shown.first, shown.second)
    }

    private var searchShownTo: DocumentSearch? = null

    override fun onSearchChanged() {
        tellSearchShown()
        invalidate()
    }

    /**
     * Brings the match from [start] until [end] into view: one already wholly on screen stays where it is, and any other is scrolled to
     * a quarter of the way down the text.
     */
    override fun onSearchMoved(start: Long, end: Long) {
        if (document == null || blocks.isEmpty()) return
        val first = caretAt(start)
        val last = caretAt(end)
        if (first != null && last != null && first.top >= 0 && last.bottom <= height) {
            invalidate()
            return
        }
        jump = start
        revealAt = start
        rebuild()
    }

    /** Selects [start] until [end], as closing the search does with the match it was on, bringing it into view. */
    fun select(start: Long, end: Long) {
        val doc = document ?: return
        selectionStart = outsideBreak(start.coerceIn(0, doc.length))
        selectionEnd = outsideBreak(end.coerceIn(0, doc.length))
        BaseInputConnection.removeComposingSpans(imeEditable)
        afterChange(setEditableSelection())
    }

    /** Where a search starts: the start of the selection, or the cursor. */
    val searchFrom: Long get() = minOf(selectionStart, selectionEnd)

    /**
     * The selected text, if it lies within one line and is no longer than [MAX_SEARCH_SEED] bytes, for the search field to start with;
     * otherwise, or while its page has yet to be read, null.
     */
    fun selectedLine(): String? {
        val from = minOf(selectionStart, selectionEnd)
        val to = maxOf(selectionStart, selectionEnd)
        if (from == to || to - from > MAX_SEARCH_SEED) return null
        return reading(null) {
            val bytes = document!!.tree.bytes(from, (to - from).toInt())
            if (bytes.any { it == NEWLINE || it == CR }) null else String(bytes, Charsets.UTF_8)
        }
    }

    // Positions

    /**
     * Where the caret at [offset] is drawn, relative to the view, or null if it is not on screen. [left] and [right] are where the
     * text of its row starts and ends.
     */
    private class Caret(val x: Float, val top: Int, val baseline: Int, val bottom: Int, val left: Float, val right: Float)

    private fun caretAt(offset: Long): Caret? {
        var top = -scrollPx
        for (block in blocks) {
            val y = top + block.textTop
            if (contains(block, offset)) {
                val ch = block.decoded.charAt((offset - block.start).toInt())
                val line = block.layout.getLineForOffset(ch)
                val layout = block.layout
                return Caret(
                    layout.getPrimaryHorizontal(ch) + textLeft,
                    y + layout.getLineTop(line),
                    y + layout.getLineBaseline(line),
                    y + layout.getLineBottom(line),
                    layout.getLineLeft(line) + textLeft,
                    layout.getLineRight(line) + textLeft,
                )
            }
            top += block.height
        }
        return null
    }

    private fun offsetAt(x: Float, y: Float): Long? {
        var top = -scrollPx
        for (block in blocks) {
            if (y < top + block.height) {
                val line = block.layout.getLineForVertical((y - top - block.textTop).toInt().coerceAtLeast(0))
                // A touch in the gutter goes to the start of the row beside it.
                val ch = block.layout.getOffsetForHorizontal(line, x - textLeft)
                return block.start + block.decoded.charToByte[ch]
            }
            top += block.height
        }
        return blocks.lastOrNull()?.let { it.start + it.textBytes }
    }

    /** Scrolls [offset], the cursor unless given, into view. */
    private fun ensureCursorVisible(offset: Long = selectionEnd) {
        if (blocks.isEmpty()) return
        val caret = caretAt(offset)
        if (caret == null) {
            val above = offset < blocks.first().start
            jump = offset
            jumpShowsScreenAbove = !above
            rebuild()
            caretAt(offset)?.let { scrollIntoView(it) }
            return
        }
        scrollIntoView(caret)
    }

    private fun scrollIntoView(caret: Caret) {
        if (caret.top < 0) {
            scrollByPixels(caret.top)
        } else if (caret.bottom > height) {
            scrollByPixels(caret.bottom - height)
        }
    }

    // Where the character before [offset] starts, or [offset] itself while its page has yet to be read, since a byte back may be
    // the middle of a character. A CR LF is stepped over whole, as the one line break it is.
    private fun previousCharStart(offset: Long): Long = reading(offset) {
        val tree = document!!.tree
        if (offset <= 0) return@reading 0L
        var p = offset - 1
        if (p > 0 && tree.byteAt(p) == NEWLINE && tree.byteAt(p - 1) == CR) return@reading p - 1
        while (p > 0 && Utf8.isContinuation(tree.byteAt(p))) p--
        maxOf(0, p)
    }

    private fun nextCharStart(offset: Long): Long = reading(offset) {
        val tree = document!!.tree
        if (offset >= tree.length) return@reading tree.length
        if (offset + 1 < tree.length && tree.byteAt(offset) == CR && tree.byteAt(offset + 1) == NEWLINE) return@reading offset + 2
        var p = offset + 1
        while (p < tree.length && Utf8.isContinuation(tree.byteAt(p))) p++
        minOf(tree.length, p)
    }

    /**
     * [offset], or the CR before it if it falls between a CR and its LF, where no caret or selection end rests; [offset] itself
     * while its page has yet to be read.
     */
    private fun outsideBreak(offset: Long): Long = reading(offset) {
        val tree = document!!.tree
        if (offset > 0 && offset < tree.length && tree.byteAt(offset) == NEWLINE && tree.byteAt(offset - 1) == CR) offset - 1 else offset
    }

    // Editing

    /** Runs [change] on the document and reports it to the highlighter, after any earlier change not yet reported, such as a save's. */
    private inline fun <T> changeDocument(change: (Document) -> T): T {
        val open = open!!
        open.reportChanges()
        // What a reload said about the document is out of date once it is edited.
        open.clearAnnouncement()
        return change(open.document).also { open.reportChanges() }
    }

    /**
     * Replaces the document's start until end with [bytes], recording [cursorBefore] as where the cursor was, for Undo to return to.
     * Returns false if it could not read the bytes the edit needs.
     */
    private fun replaceInDocument(start: Long, end: Long, bytes: ByteArray, cursorBefore: Long = selectionEnd): Boolean = try {
        changeDocument { it.replace(start, end - start, bytes, cursorBefore) }
        true
    } catch (e: IOException) {
        open?.onChangedOnDisk("edit could not read the file: $e")
        false
    }

    /**
     * Replaces start until end with [text] on behalf of the view itself (keys, paste), keeping the keyboard's window in step, and leaves
     * the cursor [cursor] characters into [text], at its end unless told otherwise. Returns false if the document could not be changed,
     * and true if it was, or there was nothing to change.
     */
    private fun replaceRange(start: Long, end: Long, text: String, cursor: Int = text.length): Boolean {
        if (document == null || readOnly) return false
        // Nothing to delete or type would still make an undo step, and leave the document with unsaved edits.
        if (start == end && text.isEmpty()) return true
        val bytes = text.toByteArray()
        val windowStart = imeWindow.toWindow(imeEditable, start)
        val windowEnd = imeWindow.toWindow(imeEditable, end)
        if (!replaceInDocument(start, end, bytes)) return false
        // Text that ends in a CR, put in before an LF, makes a CR LF, which the cursor goes before.
        selectionStart = outsideBreak(start + if (cursor >= text.length) bytes.size else text.substring(0, cursor).toByteArray().size)
        selectionEnd = selectionStart
        var inWindow = windowStart >= 0 && windowEnd >= 0
        if (inWindow) {
            muteWatcher = true
            imeEditable.replace(windowStart, windowEnd, text)
            muteWatcher = false
            inWindow = setEditableSelection()
        }
        onDocumentChanged(start, end - start, bytes.size.toLong())
        afterChange(inWindow)
        return true
    }

    private fun replaceSelection(text: String, cursor: Int = text.length) =
        replaceRange(minOf(selectionStart, selectionEnd), maxOf(selectionStart, selectionEnd), text, cursor)

    // The ending last found of the first line break of [breakFoundIn], the document shown when it was found.
    private var breakFound = "\n"
    private var breakFoundIn: OpenDocument? = null

    /**
     * The line break the editor types and pastes: the ending of the document's first line break, CR LF or LF, or LF if it has none. It is found
     * from the line index and the pages the cache holds, through [reading], never by scanning the document. While they cannot tell,
     * as before the index has reached the first break or while its page is being read, the ending last found in the document
     * stands, or LF if none has been.
     */
    internal fun lineBreak(): String {
        val open = open ?: return "\n"
        val tree = open.document.tree
        val found =
            reading(null) {
                if (tree.lineCount == 1L) {
                    "\n"
                } else {
                    tree.knownLineStart(1)?.let { start -> if (start >= 2 && tree.byteAt(start - 2) == CR) "\r\n" else "\n" }
                }
            }
        if (found != null) {
            breakFound = found
            breakFoundIn = open
        }
        return found ?: breakFound.takeIf { breakFoundIn === open } ?: "\n"
    }

    /** [text] with its line breaks as [lineBreak] gives, and where [cursor] falls in it. */
    internal fun withLineBreaks(text: String, cursor: Int = text.length): Pair<String, Int> =
        if (text.indexOf('\n') < 0) text to cursor else LineBreaks.converted(text, lineBreak(), cursor)

    /** Keeps the text on screen in place across an edit at [start] that replaced [oldLength] bytes with [newLength]. */
    private fun onDocumentChanged(start: Long, oldLength: Long, newLength: Long) {
        // The line breaks before the numbered block are counted again only if the edit was before it.
        if (start < numberedStart) numberedStart = -1
        val first = anchor.start
        var top =
            when {
                first >= start + oldLength -> first + newLength - oldLength
                first <= start -> first
                else -> start
            }
        val tree = document!!.tree
        top = top.coerceIn(0, tree.length)
        if (top != first) {
            anchor = anchor.copy(start = top)
            // An edit across the top line's start can leave it mid-line; the line holding it goes to the top instead.
            if (reading(false) { top > 0 && tree.byteAt(top - 1) != NEWLINE }) jump = top
        }
        rebuild()
    }

    /** Brings the cursor into view, unless [reveal] is false, and moves the keyboard's window if it needs to move. */
    private fun afterChange(inWindow: Boolean, reveal: Boolean = true) {
        theirsSelection = null
        actionMode?.let { if (selectionStart == selectionEnd) it.finish() else it.invalidateContentRect() }
        if (reveal) ensureCursorVisible()
        moveWindowIfNeeded(inWindow)
        scheduleFrameLog()
        changed()
        invalidate()
    }

    private fun changed() {
        refusedSelection?.let { (from, to) ->
            if (from != minOf(selectionStart, selectionEnd) || to != maxOf(selectionStart, selectionEnd)) {
                refusedSelection = null
                open?.clearNotice()
            }
        }
        open?.onEdited(selectionStart != selectionEnd)
        if (cursorHandle && (selectionStart != selectionEnd || selectionEnd != cursorHandleAt || document?.revision != cursorHandleRevision)) {
            hideCursorHandle()
        }
        updateSnippetChip()
        onChanged()
    }

    private fun moveCursor(to: Long, extend: Boolean) {
        selectionEnd = outsideBreak(to)
        if (!extend) selectionStart = selectionEnd
        BaseInputConnection.removeComposingSpans(imeEditable)
        afterChange(setEditableSelection())
    }

    fun undo() {
        if (readOnly) return
        val cursor = changeDocument { it.undo(selectionEnd) } ?: return
        afterHistoryStep(cursor)
    }

    fun redo() {
        if (readOnly) return
        val cursor = changeDocument { it.redo(selectionEnd) } ?: return
        afterHistoryStep(cursor)
    }

    private fun afterHistoryStep(cursor: Long) {
        theirsSelection = null
        val tree = document!!.tree
        selectionEnd = outsideBreak(cursor.coerceIn(0, tree.length))
        selectionStart = selectionEnd
        numberedStart = -1
        if (anchor.start > tree.length) anchor = ScrollAnchor(tree.length)
        jump = jump ?: anchor.start.takeIf { start -> reading(false) { start > 0 && tree.byteAt(start - 1) != NEWLINE } }
        rebuild()
        actionMode?.finish()
        ensureCursorVisible()
        rebase()
        scheduleFrameLog()
        changed()
    }

    /**
     * Copies the selection to the clipboard. It is read from the version shown now on a thread of its own, so the main thread never
     * waits on storage, and put on the clipboard once read. Returns false if nothing is selected, or more than the clipboard takes,
     * which the line under the name then says until the selection changes.
     */
    fun copy(): Boolean {
        val open = open ?: return false
        // The other side's lines are in memory, and only those laid out, a few screens' worth, can be selected.
        theirsSelection?.let { selection ->
            val text = theirsSelected ?: return false
            if (selection.min == selection.max) return false
            try {
                clipboard.setPrimaryClip(ClipData.newPlainText(open.name, text))
            } catch (e: RuntimeException) {
                runeLog("copy failed: $e")
                open.refuse("Could not copy: ${e.message}")
            }
            return true
        }
        val tree = document?.tree ?: return false
        val from = minOf(selectionStart, selectionEnd)
        val to = maxOf(selectionStart, selectionEnd)
        if (from == to) return false
        if (to - from > MAX_COPY) {
            runeLog("copy refused: ${to - from} bytes is more than $MAX_COPY")
            open.refuse("Too much to copy: ${formatBytes(to - from)} selected, and the clipboard takes ${formatBytes(MAX_COPY.toLong())}")
            refusedSelection = from to to
            return false
        }
        open.readText(tree, from, to) { text ->
            try {
                clipboard.setPrimaryClip(ClipData.newPlainText(open.name, text))
            } catch (e: RuntimeException) {
                // A clip larger than the system takes, which the limit above should prevent.
                runeLog("copy failed: $e")
                open.refuse("Could not copy: ${e.message}")
                refusedSelection = from to to
            }
        }
        return true
    }

    /** Copies the selection, as [copy] does, and deletes it at once; the copy reads the version from before the deletion. */
    fun cut() {
        if (readOnly) return
        // The other side's lines are not the document's, so cutting from them only copies.
        val theirs = theirsSelection != null
        if (copy() && !theirs) replaceSelection("")
    }

    /**
     * Puts the clipboard's text in place of the selection, as Paste on the bar or the selection's toolbar, Ctrl+V, and the keyboard's
     * Paste do, with its line breaks, LF or CR LF, taking the document's ending (see [lineBreak]).
     */
    fun paste() {
        val clip = clipboard.primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).coerceToText(context).toString()
        if (text.isNotEmpty()) replaceSelection(withLineBreaks(text).first)
    }

    /**
     * Does what the Tab key does: nests a Markdown list item, or those selected, as [ListIndent] decides, or else types a tab in place
     * of the selection. The bar offers it because Gboard has no Tab key.
     */
    fun tab() {
        if (!indentList(outdent = false)) replaceSelection("\t")
    }

    /**
     * Breaks the line at the cursor and leaves the cursor before the break, as Emacs's C-o does, in place of the selection as Enter
     * would, but never continuing a list. At the start of a line it opens an empty line above it with the cursor on it, which at the
     * top of the document keeps the top on screen. The change is an undo step of its own.
     */
    fun openLine() {
        val doc = open?.document ?: return
        if (readOnly) return
        doc.endUndoGroup()
        if (replaceSelection(lineBreak(), cursor = 0)) doc.endUndoGroup()
    }

    /**
     * Nests the Markdown list item at the cursor, or outdents it if [outdent], as Tab or Shift+Tab does, or those in a selection
     * across lines, as [ListIndent] decides, and returns whether it did. The change is an undo step of its own. Like Enter's list
     * continuation, it reads only the keyboard's window, so on a line that starts before the window, Tab types a tab. What the
     * keyboard is composing is finished first, as committing text would, so that the keyboard's next word does not replace it.
     */
    internal fun indentList(outdent: Boolean): Boolean {
        if (document == null || readOnly || open?.dialect == null) return false
        val e = imeEditable
        val from = Selection.getSelectionStart(e)
        val to = Selection.getSelectionEnd(e)
        if (from < 0 || to < 0) return false
        val min = minOf(from, to)
        val max = maxOf(from, to)
        val lineStart = e.lastIndexOf('\n', min - 1) + 1
        if (lineStart == 0 && imeWindow.start > 0) return false
        // The window's first line may start before the window, so the item above is looked for only from its first whole line.
        val textStart = if (imeWindow.start > 0) e.indexOf('\n') + 1 else 0
        val tab = ListIndent.tab(e.subSequence(textStart, e.length), min - textStart, max - textStart, outdent) ?: return false
        val composing = BaseInputConnection.getComposingSpanStart(e) >= 0
        BaseInputConnection.removeComposingSpans(e)
        // The edit may move the keyboard's window, so the offsets in this one are read with it.
        val window = imeWindow
        selectionStart = window.toDocument(e, from)
        selectionEnd = window.toDocument(e, to)
        if (tab.start != tab.end || tab.text.isNotEmpty()) {
            // A document that could not be read is left as it was, and the selection with it.
            if (!replaceRange(window.toDocument(e, textStart + tab.start), window.toDocument(e, textStart + tab.end), tab.text)) {
                if (composing) reportSelection()
                return true
            }
            // So that what is typed next, such as a space after a task box, is not undone with the indentation.
            open?.document?.endUndoGroup()
        }
        val start = window.toDocument(e, textStart + tab.selectionStart)
        val end = window.toDocument(e, textStart + tab.selectionEnd)
        // A selection made from its end keeps its direction.
        val (anchor, focus) = if (from > to) end to start else start to end
        if (anchor != selectionStart || focus != selectionEnd) {
            selectionStart = anchor
            moveCursor(focus, extend = true)
        }
        if (composing) reportSelection()
        return true
    }

    /**
     * Types Enter in place of the selection where Enter continues a Markdown list item or quote, as [ListContinuation] decides,
     * and returns whether it did; otherwise Enter types a plain line break. Either takes the document's ending (see [lineBreak]).
     * It reads only the keyboard's window, which holds the selection as the keyboard last left it, so Enter on a line that starts
     * before the window types a plain line break.
     */
    internal fun continueList(): Boolean {
        if (document == null || readOnly || open?.dialect == null) return false
        val e = imeEditable
        val from = Selection.getSelectionStart(e)
        val to = Selection.getSelectionEnd(e)
        if (from < 0 || to < 0 || BaseInputConnection.getComposingSpanStart(e) >= 0) return false
        val min = minOf(from, to)
        val max = maxOf(from, to)
        val lineStart = e.lastIndexOf('\n', min - 1) + 1
        if (lineStart == 0 && imeWindow.start > 0) return false
        // The window's first line may start before the window, so an item's parent is looked for only from its first whole line.
        val textStart = if (imeWindow.start > 0) e.indexOf('\n') + 1 else 0
        val lineEnd = e.indexOf('\n', max)
        val reachesEnd = lineEnd >= 0 || imeWindow.toDocument(e, e.length) == document?.length
        val restBlank = reachesEnd && e.subSequence(max, if (lineEnd >= 0) lineEnd else e.length).isBlank()
        val enter = ListContinuation.enter(e.subSequence(textStart, min), restBlank) ?: return false
        selectionStart = imeWindow.toDocument(e, from)
        selectionEnd = imeWindow.toDocument(e, to)
        replaceRange(imeWindow.toDocument(e, min), imeWindow.toDocument(e, max), withLineBreaks(enter).first)
        return true
    }

    /**
     * Outdents the Markdown list item or quoted line at the cursor where Backspace does, as [ListContinuation.backspace] decides,
     * and returns whether it did; otherwise Backspace deletes a character. The change is one edit and an undo step of its own. Like
     * Enter's list continuation, it reads only the keyboard's window, so on a line that starts before the window, Backspace deletes
     * a character.
     */
    internal fun outdentList(): Boolean {
        if (document == null || readOnly || open?.dialect == null) return false
        val e = imeEditable
        val cursor = Selection.getSelectionEnd(e)
        if (cursor < 0 || Selection.getSelectionStart(e) != cursor || BaseInputConnection.getComposingSpanStart(e) >= 0) return false
        val lineStart = e.lastIndexOf('\n', cursor - 1) + 1
        if (lineStart == 0 && imeWindow.start > 0) return false
        // The window's first line may start before the window, so an item's parent is looked for only from its first whole line.
        val textStart = if (imeWindow.start > 0) e.indexOf('\n') + 1 else 0
        val lineEnd = e.indexOf('\n', cursor).let { if (it < 0) e.length else it }
        val text = ListContinuation.backspace(e.subSequence(textStart, cursor), e.subSequence(cursor, lineEnd)) ?: return false
        val doc = open?.document ?: return false
        selectionStart = imeWindow.toDocument(e, cursor)
        selectionEnd = selectionStart
        doc.endUndoGroup()
        if (replaceRange(imeWindow.toDocument(e, lineStart), selectionEnd, text)) doc.endUndoGroup()
        return true
    }

    /**
     * The snippets offered at the cursor, the longest trigger first, each with where its trigger starts in document bytes (see
     * [SnippetMatch.offers]). They are offered in a document that can be edited, with no selection, for the file's type. Only the
     * keyboard's window is read, never storage, so a trigger at the very start of a window that starts after the document's start
     * is not offered.
     */
    internal fun snippetOffers(): List<Pair<Long, SnippetOffer>> {
        val file = open?.file ?: return emptyList()
        if (document == null || readOnly || selectionStart != selectionEnd || snippets.isEmpty()) return emptyList()
        val e = imeEditable
        val cursor = imeWindow.toWindow(e, selectionEnd)
        if (cursor < 0) return emptyList()
        val today = SnippetDate.today(snippetClock ?: Clock.systemDefaultZone())
        return SnippetMatch.offers(snippets, e, cursor, imeWindow.start == 0L, file.typeName, today).map { imeWindow.toDocument(e, it.start) to it }
    }

    /** The labels of the snippets offered at the cursor, in the chip's order, for tests. */
    internal val snippetsOffered: List<String> get() = snippetOffers().map { it.second.label }

    /** The labels the chip shows, in its order, or none while it is not shown, for tests. */
    internal val snippetChipLabels: List<String> get() = if (snippetChip == null) emptyList() else chipOffers.map { it.second.label }

    /**
     * Shows the chip at the cursor, one item for each snippet offered there, while any is, and closes it once none is or the view
     * loses focus. A chip that would show the same offers stays as it is.
     */
    private fun updateSnippetChip() {
        val offers = snippetOffers()
        if (offers.isEmpty() || !isFocused) {
            snippetChip?.finish()
            return
        }
        if (snippetChip != null && sameOffers(offers, chipOffers)) return
        snippetChip?.finish()
        chipOffers = offers
        snippetChip = startActionMode(snippetCallback, ActionMode.TYPE_FLOATING)
    }

    private fun sameOffers(a: List<Pair<Long, SnippetOffer>>, b: List<Pair<Long, SnippetOffer>>) =
        a.map { (at, offer) -> Triple(at, offer.snippet, offer.expansion) } == b.map { (at, offer) -> Triple(at, offer.snippet, offer.expansion) }

    /**
     * Replaces the trigger before the cursor with the snippet of [offer], whose trigger starts at [at], in one edit and so one undo
     * step, leaving the cursor where the snippet puts it. Its line breaks take the document's ending, as a typed one does. The
     * snippet is offered afresh first, so its date is today's as it is tapped. Returns false, changing nothing, if the snippet is no
     * longer offered there.
     */
    internal fun insertSnippet(at: Long, offer: SnippetOffer): Boolean {
        val current = snippetOffers().firstOrNull { (now, it) -> now == at && it.snippet == offer.snippet }?.second ?: return false
        val (text, cursor) = withLineBreaks(current.expansion.text, current.expansion.cursor)
        return replaceRange(at, selectionEnd, text, cursor)
    }

    /**
     * Inserts the snippet the chip shows first, the longest trigger, as tapping its item does, for Enter, and returns whether it did.
     * It does nothing while no chip is shown, or while the keyboard holds a selection other than the editor's, as within a batch of
     * its edits that moved the cursor, since the chip then shows what was offered before.
     */
    internal fun insertFirstSnippet(): Boolean {
        if (snippetChip == null) return false
        val (at, offer) = chipOffers.firstOrNull() ?: return false
        val e = imeEditable
        val from = Selection.getSelectionStart(e)
        val to = Selection.getSelectionEnd(e)
        if (from < 0 || to < 0 || imeWindow.toDocument(e, from) != selectionStart || imeWindow.toDocument(e, to) != selectionEnd) return false
        if (!insertSnippet(at, offer)) return false
        // Enter ends the word the keyboard was composing, as the line break it would have typed does.
        if (BaseInputConnection.getComposingSpanStart(imeEditable) >= 0) {
            BaseInputConnection.removeComposingSpans(imeEditable)
            reportSelection()
        }
        return true
    }

    /** Inserts the snippet the chip offers [index]th, as tapping its item does, for tests. */
    internal fun insertSnippet(index: Int = 0): Boolean {
        val (at, offer) = snippetOffers().getOrNull(index) ?: return false
        return insertSnippet(at, offer)
    }

    private val snippetCallback =
        object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                chipOffers.forEachIndexed { index, (_, offer) -> menu.add(Menu.NONE, Menu.FIRST + index, index, offer.label) }
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val chosen = chipOffers.getOrNull(item.itemId - Menu.FIRST)
                mode.finish()
                if (chosen == null || !insertSnippet(chosen.first, chosen.second)) updateSnippetChip()
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (snippetChip === mode) snippetChip = null
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val caret = caretAt(selectionEnd)
                if (caret == null) {
                    outRect.set(textLeft, 0, width - padding, height)
                } else {
                    outRect.set(caret.x.toInt(), caret.top, caret.x.toInt() + 1, caret.bottom)
                }
            }
        }

    /** The version shown, and the selection in it, or the cursor twice, for the word count; null while no document is shown. */
    fun wordCountTarget(): Triple<PieceTree, Long, Long>? {
        val tree = document?.tree ?: return null
        return Triple(tree, minOf(selectionStart, selectionEnd), maxOf(selectionStart, selectionEnd))
    }

    fun selectAll() {
        // Selecting a whole multi-gigabyte document is legal; the keyboard's window then holds only the end with the cursor.
        selectionStart = 0
        selectionEnd = document?.length ?: 0
        afterChange(setEditableSelection())
    }

    // The keyboard's window

    private val watcher =
        object : TextWatcher {
            private var byteStart = 0L
            private var byteLength = 0L

            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {
                if (muteWatcher || s !== imeEditable) return
                byteStart = imeWindow.toDocument(s, start)
                byteLength = Utf8.length(s, start, start + count)
            }

            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
                if (muteWatcher || s !== imeEditable) return
                val bytes = s.subSequence(start, start + count).toString().toByteArray()
                if (replaceInDocument(byteStart, byteStart + byteLength, bytes, if (keyboardCursor >= 0) keyboardCursor else selectionEnd)) {
                    if (keyboardCursor >= 0) keyboardCursor = movedBy(keyboardCursor, byteStart, byteLength, bytes.size.toLong())
                    onDocumentChanged(byteStart, byteLength, bytes.size.toLong())
                } else {
                    // The window now differs from the document; a new window, built from the document, replaces it.
                    post { rebase() }
                }
            }

            override fun afterTextChanged(s: Editable) = Unit
        }

    /** Puts the editable's selection where the document's is. Returns false if the selection is outside the window. */
    private fun setEditableSelection(): Boolean {
        val start = imeWindow.toWindow(imeEditable, selectionStart)
        val end = imeWindow.toWindow(imeEditable, selectionEnd)
        if (start < 0 || end < 0) return false
        Selection.setSelection(imeEditable, start, end)
        return true
    }

    /**
     * Called as each keyboard call arrives, before it is applied. A [stale] call, made to a window the editor has since moved, goes
     * unapplied, so it starts no change of its own: were it to, the next call would compare the selection with what it was before
     * the window moved, and bring the cursor into view as if the keyboard had moved it. A call [refused] while the editor is
     * read-only goes unapplied too.
     *
     * An unapplied call starts no keystroke timing, since it reaches no frame of its own, and the next call's interaction would
     * otherwise be timed from it.
     */
    internal fun onKeyboardCall(op: String, stale: Boolean = false, refused: Boolean = false) {
        lastKeyboardCall = SystemClock.uptimeMillis()
        if (!stale && revisionBeforeCalls == null) {
            revisionBeforeCalls = document?.revision
            selectionBeforeCalls = selectionStart
            cursorBeforeCalls = selectionEnd
        }
        if (pendingInput == null && !stale && !refused) {
            pendingInput = op
            pendingInputNanos = SystemClock.elapsedRealtimeNanos()
        }
    }

    /**
     * Where the cursor was, in document bytes, as the keyboard's call being applied found it, moved with each edit the call has
     * made since; -1 outside a call. Each edit records it as the cursor before the edit, for Undo to return to. The editor's own
     * selection is not it: that catches up with the keyboard only once it has finished, so a call that makes two edits, as
     * deleteSurroundingText does with text both before and after the cursor, would otherwise give its second a cursor from before
     * its first, which can fall inside a character of the version the second edit changes.
     */
    private var keyboardCursor = -1L

    /** Called as a keyboard call starts, before any call it makes of its own, such as replaceText's of setSelection. */
    internal fun onKeyboardCallStarted() {
        val end = Selection.getSelectionEnd(imeEditable)
        keyboardCursor = if (end >= 0) imeWindow.toDocument(imeEditable, end) else -1
    }

    /** Called as a keyboard call that [onKeyboardCallStarted] was called for finishes. */
    internal fun onKeyboardCallFinished() {
        keyboardCursor = -1
    }

    /** [offset] after an edit at [start] replaced [removed] bytes with [inserted]: within the removed bytes, [start]. */
    private fun movedBy(offset: Long, start: Long, removed: Long, inserted: Long): Long = when {
        offset >= start + removed -> offset + inserted - removed
        offset > start -> start
        else -> offset
    }

    /** Called once the keyboard has finished a change to the window. */
    internal fun onImeEditsDone() {
        val e = imeEditable
        var start = Selection.getSelectionStart(e)
        var end = Selection.getSelectionEnd(e)
        // An end the keyboard left between a CR and its LF goes before the CR; the connection keeps its own moves out of there.
        if (LineBreaks.splits(e, start) || LineBreaks.splits(e, end)) {
            if (LineBreaks.splits(e, start)) start--
            if (LineBreaks.splits(e, end)) end--
            Selection.setSelection(e, start, end)
        }
        if (start >= 0 && end >= 0) {
            selectionStart = imeWindow.toDocument(e, start)
            selectionEnd = imeWindow.toDocument(e, end)
        }
        // Calls that changed nothing, such as the finishComposingText Gboard sends as the editor loses focus, leave the text
        // where it is rather than scrolling back to the cursor.
        val before = revisionBeforeCalls
        val changed = before != null && (document?.revision != before || selectionStart != selectionBeforeCalls || selectionEnd != cursorBeforeCalls)
        revisionBeforeCalls = null
        // A handle being dragged keeps itself in view, rather than the cursor.
        afterChange(inWindow = true, reveal = changed && draggingHandle == null)
    }

    // The version and selection before the keyboard's calls since it last finished a change, or null between changes.
    private var revisionBeforeCalls: Long? = null
    private var selectionBeforeCalls = 0L
    private var cursorBeforeCalls = 0L

    private fun nearEdge(): Boolean {
        val e = imeEditable
        return windowPolicy.needsRebase(
            Selection.getSelectionStart(e),
            Selection.getSelectionEnd(e),
            e.length,
            imeWindow,
            Utf8.length(e),
            document?.length ?: 0,
        )
    }

    private val deferredMove = Runnable { moveWindowIfNeeded(inWindow = true) }

    /**
     * Moves the keyboard's window as [ImeWindowPolicy.decide] decides, and tells the keyboard where the selection is. While a
     * handle is dragged, the window moves only once the end the handle moves has left it, around that end, so that a selection
     * larger than the window does not move it every frame the text scrolls under the handle. A selection that does not fit is
     * left out of the window's text, as it is after a move, rather than left where the window last saw it, where a keyboard call
     * that takes the selection from the window would put it back.
     */
    private fun moveWindowIfNeeded(inWindow: Boolean) {
        removeCallbacks(deferredMove)
        draggingHandle?.let { handle ->
            val dragged =
                when (handle) {
                    Handle.START -> minOf(selectionStart, selectionEnd)
                    Handle.END -> maxOf(selectionStart, selectionEnd)
                    Handle.CURSOR -> selectionEnd
                }
            if (imeWindow.toWindow(imeEditable, dragged) < 0) {
                rebase(dragged)
            } else {
                if (!inWindow) Selection.removeSelection(imeEditable)
                reportSelection()
            }
            return
        }
        when (val move = windowPolicy.decide(inWindow, inWindow && nearEdge(), lastKeyboardCall, SystemClock.uptimeMillis())) {
            ImeWindowPolicy.Move.Now -> rebase()

            is ImeWindowPolicy.Move.At -> {
                reportSelection()
                postDelayed(deferredMove, move.time - SystemClock.uptimeMillis())
            }

            ImeWindowPolicy.Move.None -> reportSelection()
        }
    }

    private fun reportSelection() {
        val e = imeEditable
        val values =
            intArrayOf(
                Selection.getSelectionStart(e),
                Selection.getSelectionEnd(e),
                BaseInputConnection.getComposingSpanStart(e),
                BaseInputConnection.getComposingSpanEnd(e),
            )
        if (!values.contentEquals(reported)) {
            values.copyInto(reported)
            imm.updateSelection(this, values[0], values[1], values[2], values[3])
        }
        if (extractedTextToken >= 0) imm.updateExtractedText(this, extractedTextToken, extractedText())
        if (monitorCursor) postCursorAnchorInfo()
    }

    /**
     * Moves the keyboard's window to centre on [around], the cursor unless given, and restarts input so that the keyboard reads it
     * afresh.
     */
    private fun rebase(around: Long = selectionEnd) {
        val tree = document?.tree ?: return
        removeCallbacks(deferredMove)
        val text =
            try {
                val span = windowPolicy.span(around, tree.length) { tree.byteAt(it) }
                imeWindow = ImeWindow(span.first)
                String(tree.bytes(span.first, (span.last + 1 - span.first).toInt()), Charsets.UTF_8)
            } catch (e: IOException) {
                open?.onChangedOnDisk("the keyboard's window could not read the file: $e")
                imeWindow = ImeWindow(around)
                ""
            }
        imeEditable =
            SpannableStringBuilder(text).also {
                it.setSpan(watcher, 0, it.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
            }
        setEditableSelection()
        reported.fill(-2)
        extractedTextToken = -1
        // Calls made to the window before, which go unapplied, are no part of a change to this one.
        revisionBeforeCalls = null
        windowMovesMade++
        runeLog("window moved to ${imeWindow.start} (${text.length} chars) cursor=$selectionEnd")
        imm.restartInput(this)
        reportSelection()
    }

    internal fun extractedText(): ExtractedText {
        val e = imeEditable
        return ExtractedText().apply {
            text = SpannableStringBuilder(e)
            startOffset = 0
            partialStartOffset = -1
            partialEndOffset = -1
            selectionStart = Selection.getSelectionStart(e)
            selectionEnd = Selection.getSelectionEnd(e)
            flags = 0
        }
    }

    internal fun performContextMenuAction(id: Int): Boolean {
        when (id) {
            android.R.id.selectAll -> selectAll()
            android.R.id.copy -> copy()
            android.R.id.cut -> cut()
            android.R.id.paste -> paste()
            else -> return false
        }
        return true
    }

    /** Starts or stops reporting the cursor's place on screen to the keyboard, which Gboard asks for. */
    internal fun requestCursorUpdates(mode: Int): Boolean {
        monitorCursor = mode and InputConnection.CURSOR_UPDATE_MONITOR != 0
        if (mode and InputConnection.CURSOR_UPDATE_IMMEDIATE != 0) sendCursorAnchorInfo()
        return true
    }

    /** Sends the cursor's place once the current change has been laid out, at most once a frame. */
    private fun postCursorAnchorInfo() {
        if (cursorUpdatePosted) return
        cursorUpdatePosted = true
        postOnAnimation {
            cursorUpdatePosted = false
            if (monitorCursor) sendCursorAnchorInfo()
        }
    }

    private fun sendCursorAnchorInfo() {
        val e = imeEditable
        val builder = CursorAnchorInfo.Builder()
        builder.setSelectionRange(Selection.getSelectionStart(e), Selection.getSelectionEnd(e))
        val composingStart = BaseInputConnection.getComposingSpanStart(e)
        val composingEnd = BaseInputConnection.getComposingSpanEnd(e)
        if (composingStart in 0 until composingEnd) builder.setComposingText(composingStart, e.subSequence(composingStart, composingEnd))
        getLocationOnScreen(location)
        screenMatrix.setTranslate(location[0].toFloat(), location[1].toFloat())
        builder.setMatrix(screenMatrix)
        caretAt(selectionEnd)?.let { caret ->
            val visible = caret.top >= 0 && caret.bottom <= height
            val flags = if (visible) CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION else CursorAnchorInfo.FLAG_HAS_INVISIBLE_REGION
            builder.setInsertionMarkerLocation(caret.x, caret.top.toFloat(), caret.baseline.toFloat(), caret.bottom.toFloat(), flags)
        }
        val bounds = RectF(0f, 0f, width.toFloat(), height.toFloat())
        builder.setEditorBoundsInfo(EditorBoundsInfo.Builder().setEditorBounds(bounds).setHandwritingBounds(bounds).build())
        imm.updateCursorAnchorInfo(this, builder.build())
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (document == null) return null
        outAttrs.inputType =
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
        outAttrs.initialSelStart = Selection.getSelectionStart(imeEditable)
        outAttrs.initialSelEnd = Selection.getSelectionEnd(imeEditable)
        outAttrs.setInitialSurroundingText(imeEditable)
        // Gboard opens its handwriting mode rather than the keyboard if it believes a stylus focused the editor.
        outAttrs.initialToolType = lastToolType
        return EditorInputConnection(this, imeEditable)
    }

    // Keys

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (onShortcut(event)) return true
        val doc = document ?: return super.onKeyDown(keyCode, event)
        val shift = event.isShiftPressed
        val selMin = minOf(selectionStart, selectionEnd)
        val selMax = maxOf(selectionStart, selectionEnd)
        when (keyCode) {
            KeyEvent.KEYCODE_DEL -> {
                if (selMin != selMax) {
                    replaceRange(selMin, selMax, "")
                } else if (!outdentList() && selectionEnd > 0) {
                    replaceRange(previousCharStart(selectionEnd), selectionEnd, "")
                }
            }

            KeyEvent.KEYCODE_FORWARD_DEL -> {
                if (selMin != selMax) {
                    replaceRange(selMin, selMax, "")
                } else if (selectionEnd < doc.length) {
                    replaceRange(selectionEnd, nextCharStart(selectionEnd), "")
                }
            }

            // Ctrl+Shift+Enter opens a line, leaving the cursor before the break. Enter alone takes the snippet chip's first offer.
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> when {
                event.isCtrlPressed && shift && !event.isAltPressed -> openLine()
                event.hasNoModifiers() && insertFirstSnippet() -> Unit
                !continueList() -> replaceSelection(lineBreak())
            }

            // Shift+Tab outdents a list item, and elsewhere does nothing.
            KeyEvent.KEYCODE_TAB if !event.isCtrlPressed && !event.isAltPressed -> if (!indentList(outdent = shift) && !shift) replaceSelection("\t")

            KeyEvent.KEYCODE_DPAD_LEFT -> moveCursor(if (selMin != selMax && !shift) selMin else previousCharStart(selectionEnd), shift)

            KeyEvent.KEYCODE_DPAD_RIGHT -> moveCursor(if (selMin != selMax && !shift) selMax else nextCharStart(selectionEnd), shift)

            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> moveVertically(if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1, shift)

            KeyEvent.KEYCODE_MOVE_HOME -> reading(Unit) { moveCursor(lineStartFor(selectionEnd), shift) }

            // To the line's end: its LF, which moving the cursor takes back before the CR if the line ends in CR LF.
            KeyEvent.KEYCODE_MOVE_END -> reading(Unit) {
                val newline = doc.tree.indexOf(NEWLINE, selectionEnd, selectionEnd + Blocks.MAX_BLOCK)
                moveCursor(if (newline >= 0) newline else minOf(doc.length, selectionEnd + Blocks.MAX_BLOCK), shift)
            }

            KeyEvent.KEYCODE_Z if event.isCtrlPressed -> if (shift) redo() else undo()

            KeyEvent.KEYCODE_Y if event.isCtrlPressed -> redo()

            KeyEvent.KEYCODE_A if event.isCtrlPressed -> selectAll()

            KeyEvent.KEYCODE_C if event.isCtrlPressed -> copy()

            KeyEvent.KEYCODE_X if event.isCtrlPressed -> cut()

            KeyEvent.KEYCODE_V if event.isCtrlPressed -> paste()

            else -> {
                val c = event.unicodeChar
                // A dead key, such as the accent that right Alt and E type, gives its accent with a flag set, which is no character.
                if (c == 0 || !Character.isValidCodePoint(c) || event.isCtrlPressed) return super.onKeyDown(keyCode, event)
                replaceSelection(String(Character.toChars(c)))
            }
        }
        return true
    }

    private fun moveVertically(direction: Int, extend: Boolean) {
        ensureCursorVisible()
        var caret = caretAt(selectionEnd) ?: return
        // The row above or below, past an overlap's strip and the other side's lines, which take no caret, scrolling it into view.
        repeat(3) {
            val targetY = textRowAt(caret.top + direction * rowHeight + rowHeight / 2, direction)
            if (targetY != null && targetY in 0 until height) {
                val target = offsetAt(caret.x, targetY.toFloat()) ?: return
                moveCursor(target, extend)
                return
            }
            val by =
                when {
                    targetY == null -> direction * rowHeight
                    targetY < 0 -> targetY - rowHeight / 2
                    else -> targetY - height + rowHeight
                }
            scrollByPixels(by)
            caret = caretAt(selectionEnd) ?: return
        }
    }

    /**
     * [y], or if it falls on an overlap's strip or the other side's lines, the middle of the nearest row of text beyond them in
     * [direction]: null if that row is not laid out.
     */
    private fun textRowAt(y: Int, direction: Int): Int? {
        var top = -scrollPx
        var previousTextEnd: Int? = null
        for ((i, block) in blocks.withIndex()) {
            val textTop = top + block.textTop
            val textEnd = textTop + block.layout.height
            val blockEnd = top + block.height
            if (y < top) return y
            if (y < textTop) return if (direction > 0) textTop + rowHeight / 2 else previousTextEnd?.let { it - rowHeight / 2 }
            if (y < textEnd) return y
            if (y < blockEnd) {
                if (direction < 0) return textEnd - rowHeight / 2
                val next = blocks.getOrNull(i + 1) ?: return null
                return blockEnd + next.textTop + rowHeight / 2
            }
            previousTextEnd = textEnd
            top = blockEnd
        }
        return y
    }

    // Touch

    /** Counts taps in a row, which the gesture detector reports one at a time. */
    private val taps = TapCounter(ViewConfiguration.getDoubleTapTimeout().toLong(), ViewConfiguration.get(context).scaledDoubleTapSlop.toFloat())

    // Where the first tap of the current run put the cursor, in which version of which document. The keyboard it opens can shrink
    // the view and scroll the text before the run's next tap, so later taps select at this offset rather than at their own point,
    // which the double-tap slop keeps close to the first.
    private var runOffset = 0L
    private var runRevision = -1L
    private var runDocument: OpenDocument? = null

    /**
     * Where the [count]th tap of a run at [x], [y] selects: where the first tap put the cursor, if the document is unchanged since
     * and that offset is still on screen, and otherwise the offset at the tap's own point.
     */
    private fun tapOffset(count: Int, x: Float, y: Float): Long? {
        val open = open ?: return null
        val sameRun = count > 1 && runDocument === open && runRevision == open.document.revision
        if (sameRun && blocks.any { contains(it, runOffset) }) return runOffset
        return offsetAt(x, y)
    }

    private val gestures =
        GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean {
                    scroller.forceFinished(true)
                    dragRemainder = 0f
                    dragStarted = false
                    return true
                }

                override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                    taps.cancel()
                    // The detector's first scroll of a drag spans the whole touch slop.
                    val slop = if (dragStarted) 0f else min(abs(distanceY), touchSlop).withSign(distanceY)
                    dragStarted = true
                    dragRemainder += distanceY - slop
                    val step = dragRemainder.toInt()
                    dragRemainder -= step
                    if (step != 0) scrollByPixels(step)
                    return true
                }

                override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                    fling(-velocityY.toInt())
                    return true
                }

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    tap(e)
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    taps.cancel()
                    pieceHit(e.y)?.let { (piece, top) ->
                        if (piece is Theirs) selectTheirsWord(piece, top, e.x, e.y)
                        return
                    }
                    val offset = offsetAt(e.x, e.y) ?: return
                    requestFocus()
                    selectWordAt(offset)
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    if (selectionStart != selectionEnd) startSelectionToolbar()
                }
            },
        ).apply {
            // Taps are counted by [taps]; the detector's own double tap would swallow the second tap's onSingleTapUp.
            setOnDoubleTapListener(null)
        }

    /** A finger has lifted at [e] as a tap, which [taps] counted as it came down. */
    private fun tap(e: MotionEvent) {
        performClick()
        // A piece of an overlap takes no caret; its strip's actions settle it.
        if (tapPiece(e.x, e.y) { taps.tap(e.eventTime) }) return
        val count = taps.tap(e.eventTime)
        val offset = tapOffset(count, e.x, e.y) ?: return
        open?.cancelLineSearch()
        requestFocus()
        when (count) {
            1 -> {
                actionMode?.finish()
                moveCursor(offset, extend = false)
                showCursorHandle()
                runOffset = offset
                runRevision = document?.revision ?: -1
                runDocument = open
                imm.showSoftInput(this, 0)
            }

            2 -> {
                selectWordAt(offset)
                if (selectionStart != selectionEnd) startSelectionToolbar()
            }

            else -> selectLineAt(offset)
        }
    }

    /** Calls [action] with each piece of an overlap on screen and its top, in order, until it returns true, and returns that piece. */
    private inline fun findPiece(action: (Piece, Int) -> Boolean): Pair<Piece, Int>? {
        var top = -scrollPx
        for (block in blocks) {
            var pieceTop = top
            for (piece in block.above) {
                if (action(piece, pieceTop)) return piece to pieceTop
                pieceTop += piece.height
            }
            pieceTop = top + block.textTop + block.layout.height
            for (piece in block.below) {
                if (action(piece, pieceTop)) return piece to pieceTop
                pieceTop += piece.height
            }
            top += block.height
        }
        return null
    }

    /** The piece of an overlap at [y], and its top, if one is there. */
    private fun pieceHit(y: Float): Pair<Piece, Int>? = findPiece { piece, top -> y >= top && y < top + piece.height }

    /**
     * Handles a tap on a piece of an overlap at [x], [y], which takes no caret, as the [count]th of a run, and returns whether
     * there was one: the strip's actions settle the overlap, and a double tap on the other side's lines selects the word there.
     */
    private fun tapPiece(x: Float, y: Float, count: () -> Int): Boolean {
        val (piece, top) = pieceHit(y) ?: return false
        when (piece) {
            is Strip -> {
                taps.cancel()
                clearTheirsSelection()
                overlapPainter.actionAt(x, width, stripEnd)?.let { settle(piece.number, it) }
            }

            is Theirs -> if (count() >= 2) selectTheirsWord(piece, top, x, y) else clearTheirsSelection()
        }
        return true
    }

    // Selecting the other side's lines

    /**
     * A selection of the other side's lines of the overlap numbered [number], from [start] to [end] of its piece's text, either
     * way round. Only the lines laid out can be selected, and only within one overlap; the editor's own selection and this one
     * never coexist, and while this one is shown, the editor shows no caret.
     */
    private data class TheirsSelection(val number: Int, val start: Int, val end: Int) {
        val min: Int get() = minOf(start, end)
        val max: Int get() = maxOf(start, end)
    }

    private var theirsSelection: TheirsSelection? = null

    /** The other side's lines of the overlap numbered [number] on screen, with their top, or null if they are not on screen. */
    private fun theirsOnScreen(number: Int): Pair<Theirs, Int>? =
        findPiece { piece, _ -> piece is Theirs && piece.number == number }?.let { (piece, top) -> piece as Theirs to top }

    /** The position in [theirs]'s text nearest [x], [y], for the piece drawn at [top], or null if it has no lines. */
    private fun theirsPositionAt(theirs: Theirs, top: Int, x: Float, y: Float): Int? {
        if (theirs.lines.isEmpty()) return null
        var i = 0
        var lineTop = top + theirs.lineTop(0)
        while (i < theirs.lines.size - 1 && y >= lineTop + theirs.lines[i].height) {
            lineTop += theirs.lines[i].height
            i++
        }
        val layout = theirs.lines[i]
        val row = layout.getLineForVertical((y - lineTop).toInt().coerceAtLeast(0))
        return theirs.starts[i] + layout.getOffsetForHorizontal(row, x - textLeft)
    }

    /** Where the caret at [position] of the other side's lines of the overlap numbered [number] is drawn, or null off screen. */
    private fun theirsCaret(number: Int, position: Int): Caret? {
        val (theirs, top) = theirsOnScreen(number) ?: return null
        if (theirs.lines.isEmpty()) return null
        val i = theirs.lineOf(position)
        val ch = theirs.charOf(position)
        val layout = theirs.lines[i]
        val y = top + theirs.lineTop(i)
        val row = layout.getLineForOffset(ch)
        return Caret(
            layout.getPrimaryHorizontal(ch) + textLeft,
            y + layout.getLineTop(row),
            y + layout.getLineBaseline(row),
            y + layout.getLineBottom(row),
            layout.getLineLeft(row) + textLeft,
            layout.getLineRight(row) + textLeft,
        )
    }

    /** Selects the word of [theirs], drawn at [top], at [x], [y], by the platform's word boundaries within its line. */
    private fun selectTheirsWord(theirs: Theirs, top: Int, x: Float, y: Float) {
        val position = theirsPositionAt(theirs, top, x, y) ?: return
        val i = theirs.lineOf(position)
        val text = theirs.lines[i].text.toString()
        val ch = theirs.charOf(position)
        val words = BreakIterator.getWordInstance().apply { setText(text) }
        val end = if (ch >= text.length) BreakIterator.DONE else words.following(ch)
        val start = if (end == BreakIterator.DONE) BreakIterator.DONE else words.previous()
        if (start == BreakIterator.DONE || end == BreakIterator.DONE || start == end) return
        selectTheirs(TheirsSelection(theirs.number, theirs.starts[i] + start, theirs.starts[i] + end))
    }

    /** Shows [selection], in place of the editor's own selection, with the toolbar, which offers Copy alone. */
    private fun selectTheirs(selection: TheirsSelection) {
        requestFocus()
        if (selectionStart != selectionEnd) {
            selectionStart = selectionEnd
            BaseInputConnection.removeComposingSpans(imeEditable)
            afterChange(setEditableSelection(), reveal = false)
        }
        actionMode?.finish()
        hideCursorHandle()
        theirsSelection = selection
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        startSelectionToolbar()
        invalidate()
    }

    private fun clearTheirsSelection() {
        if (theirsSelection == null) return
        theirsSelection = null
        actionMode?.finish()
        invalidate()
    }

    /** The text selected in the other side's lines, if any is. */
    internal val theirsSelected: String?
        get() {
            val selection = theirsSelection ?: return null
            val theirs = theirsOnScreen(selection.number)?.first ?: return null
            return theirs.text.substring(selection.min, selection.max)
        }

    /** Where a touch lands on [position] of the other side's lines of the overlap numbered [number], for tests. */
    internal fun theirsPointAt(number: Int, position: Int): Pair<Float, Float>? = theirsCaret(number, position)?.let { it.x to (it.top + it.bottom) / 2f }

    /** Where the handle at the end of the selection in the other side's lines is drawn, for tests. */
    internal fun theirsEndHandlePoint(): Pair<Float, Float>? =
        theirsSelection?.let { s -> theirsCaret(s.number, s.max)?.let { it.x to it.bottom + 2 * handleRadius } }

    /** Whether the editor's own selection is shown, rather than one in the other side's lines, for tests. */
    internal val selectsText: Boolean get() = selectionStart != selectionEnd

    /**
     * Settles the open overlap numbered [number] by [choice], as an undo step of its own, keeping the text where it was on screen
     * and the cursor where it was in the text around it.
     */
    fun settle(number: Int, choice: Choice) {
        val doc = document ?: return
        if (readOnly) return
        val overlap = doc.overlaps.open.firstOrNull { it.number == number } ?: return
        val before = doc.length
        changeDocument { it.settle(number, choice, selectionEnd) }
        val delta = doc.length - before
        fun moved(offset: Long) = when {
            offset >= overlap.end -> offset + delta
            offset > overlap.start -> overlap.start
            else -> offset
        }
        selectionStart = moved(selectionStart)
        selectionEnd = moved(selectionEnd)
        actionMode?.finish()
        if (currentOverlap == number) currentOverlap = -1
        val length = overlap.end - overlap.start
        onDocumentChanged(overlap.start, length, length + delta)
        rebase()
        scheduleFrameLog()
        changed()
        invalidate()
    }

    /** Shows the strip of the open overlap numbered [number] at the top, shaded, as the previous and next arrows do. */
    fun showOverlap(number: Int) {
        val doc = document ?: return
        val overlap = doc.overlaps.open.firstOrNull { it.number == number } ?: return
        currentOverlap = number
        jump = overlap.start
        rebuild()
    }

    /** Selects the word holding [offset], by the platform's word boundaries within its block. */
    private fun selectWordAt(offset: Long) {
        val block = blocks.firstOrNull { contains(it, offset) } ?: return
        val text = block.decoded.text
        val ch = block.decoded.charAt((offset - block.start).toInt()).coerceIn(0, text.length)
        val words = BreakIterator.getWordInstance().apply { setText(text) }
        var end = if (ch >= text.length) BreakIterator.DONE else words.following(ch)
        var start = if (end == BreakIterator.DONE) BreakIterator.DONE else words.previous()
        if (start == BreakIterator.DONE || end == BreakIterator.DONE) {
            start = ch
            end = ch
        }
        selectionStart = block.start + block.decoded.charToByte[start]
        selectionEnd = block.start + block.decoded.charToByte[end]
        BaseInputConnection.removeComposingSpans(imeEditable)
        afterChange(setEditableSelection())
    }

    /**
     * Selects the line holding [offset], from just after the line break before it until just after its own, so that Cut takes the
     * line whole, or until the end of the document for the last line, which has none. It is found among the blocks on screen and
     * [Blocks.MAX_BLOCK] bytes either side of them; a line that reaches further, or needs a page not yet read, is found on a thread
     * of its own, in the version shown now, and selected once found unless the document or the selection has changed meanwhile.
     */
    private fun selectLineAt(offset: Long) {
        val open = open ?: return
        val tree = open.document.tree
        val bound = Blocks.MAX_BLOCK.toLong()
        val first = blocks.firstOrNull()?.start ?: offset
        val last = blocks.lastOrNull()?.end ?: offset
        val line =
            reading(null) {
                val start = tree.lineStartOf(offset, first - bound)
                val end = tree.lineEndOf(offset, last + bound)
                if (start != null && end != null) start to end else null
            }
        if (line != null) {
            selectLine(line.first, line.second)
            return
        }
        val asked = selectionStart to selectionEnd
        open.findLine(tree, offset) { start, end ->
            if (this.open === open && open.document.tree === tree && asked == selectionStart to selectionEnd) selectLine(start, end)
        }
    }

    /** Selects [start] until [end], a line, without scrolling, since the line's end, where the cursor is, may be far below. */
    private fun selectLine(start: Long, end: Long) {
        selectionStart = start
        selectionEnd = end
        BaseInputConnection.removeComposingSpans(imeEditable)
        afterChange(setEditableSelection(), reveal = false)
        if (selectionStart != selectionEnd) startSelectionToolbar()
    }

    private val selectionToolbar =
        object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, android.R.id.cut, 0, android.R.string.cut)
                menu.add(Menu.NONE, android.R.id.copy, 1, android.R.string.copy)
                menu.add(Menu.NONE, android.R.id.paste, 2, android.R.string.paste)
                menu.add(Menu.NONE, android.R.id.selectAll, 3, android.R.string.selectAll)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                // The other side's lines can be copied, and nothing else.
                if (theirsSelection != null) {
                    menu.findItem(android.R.id.cut).isVisible = false
                    menu.findItem(android.R.id.copy).isVisible = true
                    menu.findItem(android.R.id.paste).isVisible = false
                    menu.findItem(android.R.id.selectAll).isVisible = false
                    return true
                }
                menu.findItem(android.R.id.selectAll).isVisible = true
                val selected = selectionStart != selectionEnd
                menu.findItem(android.R.id.cut).isVisible = selected && !readOnly
                menu.findItem(android.R.id.copy).isVisible = selected
                menu.findItem(android.R.id.paste).isVisible = clipboard.hasPrimaryClip() && !readOnly
                return true
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                performContextMenuAction(item.itemId)
                if (item.itemId != android.R.id.selectAll) mode.finish()
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                actionMode = null
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val start = handleCaret(Handle.START)
                val end = handleCaret(Handle.END)
                val top = start?.top ?: 0
                val bottom = end?.bottom ?: height
                if (start != null && end != null && start.top == end.top) {
                    outRect.set(start.x.toInt(), top, end.x.toInt() + 1, bottom)
                } else {
                    outRect.set(textLeft, top, width - padding, bottom)
                }
            }
        }

    private fun startSelectionToolbar() {
        if (actionMode == null) actionMode = startActionMode(selectionToolbar, ActionMode.TYPE_FLOATING)
    }

    /** Whether something is selected, in the text or in the other side's lines of an overlap. */
    private val hasSelection: Boolean get() = theirsSelection?.let { it.start != it.end } ?: (selectionStart != selectionEnd)

    /** Where [handle] of the selection, in the text or in the other side's lines, is drawn, or null if it is not on screen. */
    private fun handleCaret(handle: Handle): Caret? {
        if (handle == Handle.CURSOR) return caretAt(selectionEnd)
        theirsSelection?.let { return theirsCaret(it.number, if (handle == Handle.START) it.min else it.max) }
        return caretAt(if (handle == Handle.START) minOf(selectionStart, selectionEnd) else maxOf(selectionStart, selectionEnd))
    }

    /** The handle within reach of a touch at [x], [y], if any: one of the selection's, or the cursor's while it is shown. */
    private fun handleAt(x: Float, y: Float): Handle? {
        fun reaches(caret: Caret): Boolean {
            val dx = x - caret.x
            val dy = y - (caret.bottom + 2 * handleRadius)
            return dx * dx + dy * dy <= handleTouchRadius * handleTouchRadius
        }
        if (!hasSelection) return cursorHandleCaret()?.takeIf { reaches(it) }?.let { Handle.CURSOR }
        return selectionHandles.firstOrNull { handle -> handleCaret(handle)?.let { reaches(it) } == true }
    }

    /** Whether the cursor's handle is drawn: while it is shown, nothing is selected, and the editor has focus, as the caret needs. */
    private val cursorHandleShown: Boolean
        get() = cursorHandle && selectionStart == selectionEnd && theirsSelection == null && hasFocus()

    /**
     * Where the cursor's handle is drawn and can be touched: while it is shown, its caret is on screen, and its stem and disc clear
     * every piece of an overlap, so that it never covers a strip's actions or the other side's lines. A drag of it carries on over
     * a piece, with the handle unseen until it clears it.
     */
    private fun cursorHandleCaret(): Caret? {
        if (!cursorHandleShown) return null
        val caret = caretAt(selectionEnd) ?: return null
        val top = caret.bottom
        val bottom = caret.bottom + 3 * handleRadius
        return caret.takeIf { findPiece { piece, pieceTop -> pieceTop < bottom && pieceTop + piece.height > top } == null }
    }

    /** Shows the cursor's handle under the cursor, for [CURSOR_HANDLE_MILLIS] unless something hides it sooner. */
    private fun showCursorHandle() {
        cursorHandle = true
        cursorHandleAt = selectionEnd
        cursorHandleRevision = document?.revision ?: -1
        hideCursorHandleSoon()
        invalidate()
    }

    /** Hides the cursor's handle once it has gone [CURSOR_HANDLE_MILLIS] untouched. */
    private fun hideCursorHandleSoon() {
        removeCallbacks(hideCursorHandleLater)
        postDelayed(hideCursorHandleLater, CURSOR_HANDLE_MILLIS)
    }

    private fun hideCursorHandle() {
        removeCallbacks(hideCursorHandleLater)
        if (!cursorHandle) return
        cursorHandle = false
        // A drag of it carries on to the finger's lift, moving nothing.
        if (draggingHandle == Handle.CURSOR) dismissMagnifier()
        invalidate()
    }

    private fun dragHandle(event: MotionEvent) {
        handleTouchX = event.x
        handleTouchY = event.y
        dragHandleTo(event.x, event.y)
    }

    /** The y of the row a dragged handle marks for a finger at [y]: the finger is below the handle, which is below the row. */
    private fun markedY(y: Float): Float = y - 2 * handleRadius - rowHeight / 2

    /**
     * How far past the bottom of the text, positive, or its top, negative, the row a dragged handle marks for a finger at [y] is,
     * or 0 while it is within the text.
     */
    private fun edgeDepth(y: Float): Float {
        val marked = markedY(y)
        return when {
            marked > height -> marked - height
            marked < 0 -> marked
            else -> 0f
        }
    }

    /**
     * Moves the dragged handle to the finger at [x], [y]. While the handle marks a row past the bottom or top of the text, and the
     * text can scroll on that way, it goes to the outermost row wholly on screen, at the finger's x, without a tick, so that the
     * text scrolling past ([stepEdgeScroll]) carries it on. A selection's handle dragged past the other becomes the selection's
     * other end, and the selection runs between them in their new order.
     */
    private fun dragHandleTo(x: Float, y: Float) {
        val handle = draggingHandle ?: return
        val depth = edgeDepth(y)
        val down = depth > 0
        val atEdge = depth != 0f && edgeRoom(down) > 0
        theirsSelection?.let { selection ->
            dragTheirsHandle(selection, handle, x, y, atEdge, down)
            return
        }
        // With no row of the text wholly on screen, as while the other side's lines fill it, the end stays where it is until one is.
        val markY = if (atEdge) wholeRowY(down) ?: return else markedY(y)
        val offset = offsetAt(x, markY) ?: return
        if (handle == Handle.CURSOR) {
            if (cursorHandleShown) dragCursorHandle(offset, x, tick = !atEdge)
            return
        }
        val min = minOf(selectionStart, selectionEnd)
        val max = maxOf(selectionStart, selectionEnd)
        val other = if (handle == Handle.START) max else min
        // Where the handles meet, the dragged one stays a character short of the other, on its own side, so that something stays
        // selected; a page not yet read, which leaves that character unknown, leaves the selection where it is.
        val end =
            when {
                offset != other -> offset
                handle == Handle.START -> previousCharStart(other)
                else -> nextCharStart(other)
            }
        if (end == other) return
        // Past the other handle, the dragged one becomes the selection's other end.
        draggingHandle = if (end < other) Handle.START else Handle.END
        selectionStart = minOf(end, other)
        selectionEnd = maxOf(end, other)
        if (!atEdge && (selectionStart != min || selectionEnd != max)) performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
        // The handle being dragged is kept in view, rather than the cursor, so that the text stays put under the finger.
        afterChange(setEditableSelection(), reveal = false)
        ensureCursorVisible(end)
        magnifierTouchX = x
        placeMagnifier()
    }

    /** Moves the cursor to [offset], under the cursor's handle being dragged at [x], keeping it in view, with a tick if [tick]. */
    private fun dragCursorHandle(offset: Long, x: Float, tick: Boolean) {
        if (tick && offset != selectionEnd) performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
        selectionStart = offset
        selectionEnd = offset
        cursorHandleAt = offset
        BaseInputConnection.removeComposingSpans(imeEditable)
        afterChange(setEditableSelection(), reveal = false)
        ensureCursorVisible()
        magnifierTouchX = x
        placeMagnifier()
    }

    /**
     * Drags [handle] of [selection] in the other side's lines, which stays within them and crosses the other handle as in the
     * text, to the finger at [x], [y]. While [atEdge], it goes to the outermost of their rows wholly on screen, at the bottom if
     * [down] or else at the top, without a tick.
     */
    private fun dragTheirsHandle(selection: TheirsSelection, handle: Handle, x: Float, y: Float, atEdge: Boolean, down: Boolean) {
        val (theirs, top) = theirsOnScreen(selection.number) ?: return
        val markY = if (atEdge) theirsWholeRowY(theirs, top, down) ?: return else markedY(y)
        val position = theirsPositionAt(theirs, top, x, markY) ?: return
        // As in the text: the handles cross, and where they meet, the dragged one stays a character short of the other.
        val other = if (handle == Handle.START) selection.max else selection.min
        val end = if (position != other) position else theirs.text.offsetByCodePoints(other, if (handle == Handle.START) -1 else 1)
        draggingHandle = if (end < other) Handle.START else Handle.END
        val moved = TheirsSelection(selection.number, minOf(end, other), maxOf(end, other))
        if (!atEdge && (moved.min != selection.min || moved.max != selection.max)) performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
        theirsSelection = moved
        invalidate()
        magnifierTouchX = x
        placeMagnifier()
    }

    // Scrolling while a handle is held past the edge of the text

    // Where the finger dragging a handle last was, whether the text is scrolling under it, when it last scrolled, and the part of a
    // pixel it has yet to scroll.
    private var handleTouchX = 0f
    private var handleTouchY = 0f
    private var edgeScrolling = false
    private var edgeScrollTime = 0L
    private var edgeScrollCarry = 0f
    private val edgeScrollStep = Runnable { stepEdgeScroll() }
    private val edgeRamp = dp(EDGE_RAMP_DP)

    /** The middle of the outermost row of the text wholly on screen, at the bottom if [down] or else at the top, or null if none is. */
    private fun wholeRowY(down: Boolean): Float? {
        var top = -scrollPx
        var found: Float? = null
        for (block in blocks) {
            wholeRowY(block.layout, top + block.textTop, down)?.let {
                found = it
                if (!down) return it
            }
            top += block.height
        }
        return found
    }

    /** As [wholeRowY], among the rows of [theirs], the other side's lines drawn at [top]. */
    private fun theirsWholeRowY(theirs: Theirs, top: Int, down: Boolean): Float? {
        var found: Float? = null
        for (i in theirs.lines.indices) {
            wholeRowY(theirs.lines[i], top + theirs.lineTop(i), down)?.let {
                found = it
                if (!down) return it
            }
        }
        return found
    }

    /** As [wholeRowY], among the rows of [layout] drawn at [top]. */
    private fun wholeRowY(layout: StaticLayout, top: Int, down: Boolean): Float? {
        var found: Float? = null
        for (row in 0 until layout.lineCount) {
            val rowTop = top + layout.getLineTop(row)
            val rowBottom = top + layout.getLineBottom(row)
            if (rowTop >= 0 && rowBottom <= height) {
                found = (rowTop + rowBottom) / 2f
                if (!down) return found
            }
        }
        return found
    }

    /**
     * How many pixels the text can scroll on towards its end, if [down], or its start, to carry the dragged handle on, or 0 once it
     * cannot: once the document's end or start is on screen, or, in the other side's lines, once their last or first line is, since
     * the handle stays within them. The handle passes the selection's other end on the way. Text not yet laid out counts as more
     * to scroll, so that a page not yet read pauses the scroll rather than ending it.
     */
    private fun edgeRoom(down: Boolean): Int {
        if (blocks.isEmpty()) return 0
        theirsSelection?.let { selection ->
            val (theirs, top) = theirsOnScreen(selection.number) ?: return 0
            if (theirs.lines.isEmpty()) return 0
            val last = theirs.lines.size - 1
            return maxOf(0, if (down) top + theirs.lineTop(last) + theirs.lines[last].height - height else -(top + theirs.lineTop(0)))
        }
        if (down) {
            if (isFinal(blocks.last()) && laidOutPast(true) <= 0) return 0
        } else {
            if (blocks.first().start == 0L && scrollPx <= 0) return 0
        }
        return Int.MAX_VALUE
    }

    /** Starts scrolling the text under a handle held past the edge of the text, or stops once it is back within it. */
    private fun updateEdgeScroll() {
        if (draggingHandle == null || edgeDepth(handleTouchY) == 0f) {
            stopEdgeScroll()
            return
        }
        if (edgeScrolling) return
        edgeScrolling = true
        edgeScrollTime = AnimationUtils.currentAnimationTimeMillis()
        edgeScrollCarry = 0f
        postOnAnimation(edgeScrollStep)
    }

    private fun stopEdgeScroll() {
        edgeScrolling = false
        removeCallbacks(edgeScrollStep)
    }

    /**
     * Scrolls the text a frame's worth, at [EdgeScroll.linesPerSecond] for how far past the edge the handle is held, whether the
     * finger moves or not, and moves the handle on with it. It lays out only what the cache holds, through [reading], so a page
     * not yet read holds the text where it is, and the scroll goes on once the page arrives. It stops where [edgeRoom] says, and
     * when the finger lifts or brings the handle back within the text; a move of the finger starts it again.
     */
    private fun stepEdgeScroll() {
        val handle = draggingHandle
        val depth = edgeDepth(handleTouchY)
        if (!edgeScrolling || handle == null || depth == 0f || (handle == Handle.CURSOR && !cursorHandleShown)) {
            stopEdgeScroll()
            return
        }
        val down = depth > 0
        val now = AnimationUtils.currentAnimationTimeMillis()
        val elapsed = (now - edgeScrollTime).coerceIn(0L, MAX_EDGE_STEP_MILLIS)
        edgeScrollTime = now
        val room = edgeRoom(down)
        if (room == 0) {
            stopEdgeScroll()
            // Where the finger points, now that the text has no further to go, as at the document's end, which the handle reaches.
            dragHandleTo(handleTouchX, handleTouchY)
            return
        }
        edgeScrollCarry += EdgeScroll.linesPerSecond(abs(depth), edgeRamp) * rowHeight * elapsed / 1000f
        val wanted = minOf(edgeScrollCarry.toInt(), room)
        if (wanted > 0) {
            // What a page not yet read holds back is dropped, rather than scrolled all at once when the page arrives.
            edgeScrollCarry -= wanted
            reading(Unit) { layOutPast(down, wanted) }
            val step = minOf(wanted, laidOutPast(down))
            if (step > 0) scrollByPixels(if (down) step else -step)
        }
        // The toolbar stays hidden while the finger is down, moving or not.
        actionMode?.hide(ActionMode.DEFAULT_HIDE_DURATION.toLong())
        dragHandleTo(handleTouchX, handleTouchY)
        // Unless moving the handle stopped it, so that a stop and a restart never leave two steps queued.
        if (edgeScrolling) postOnAnimation(edgeScrollStep)
    }

    /** The magnifier shown while a selection handle is dragged, made at the first drag. */
    private var magnifier: Magnifier? = null
    private var magnifierShown = false
    private var magnifierTouchX = 0f
    private var magnifierRefreshPosted = false

    /**
     * Built as `EditText`'s is, from the platform's `Widget.Magnifier` style and the device's dialog corner radius, except that
     * its source stays within the view at the top and bottom as well as at the sides, so that it never magnifies the screen's
     * other content.
     */
    private fun buildMagnifier(): Magnifier {
        val corners = TypedValue()
        ContextThemeWrapper(context, android.R.style.Theme_DeviceDefault).theme.resolveAttribute(android.R.attr.dialogCornerRadius, corners, true)
        return Magnifier.Builder(this)
            .setSize(dp(MAGNIFIER_WIDTH_DP).roundToInt(), dp(MAGNIFIER_HEIGHT_DP).roundToInt())
            .setInitialZoom(MAGNIFIER_ZOOM)
            .setElevation(dp(MAGNIFIER_ELEVATION_DP))
            .setCornerRadius(corners.getDimension(metrics))
            .setDefaultSourceToMagnifierOffset(0, dp(MAGNIFIER_OFFSET_DP).roundToInt())
            .setOverlay(MAGNIFIER_OVERLAY.toDrawable())
            .setClippingEnabled(true)
            .setSourceBounds(
                Magnifier.SOURCE_BOUND_MAX_VISIBLE,
                Magnifier.SOURCE_BOUND_MAX_VISIBLE,
                Magnifier.SOURCE_BOUND_MAX_VISIBLE,
                Magnifier.SOURCE_BOUND_MAX_VISIBLE,
            ).build()
    }

    /**
     * Shows the magnifier over the row of the handle being dragged, centred on the row and following the finger along it, as
     * `EditText` does. A row too tall for it is zoomed less, so that it shows whole. It hides while the finger strays more than
     * half the width it magnifies past either end of the row, or past the other handle on the same row, and while nothing is
     * selected. A row not laid out leaves it where it was.
     */
    private fun placeMagnifier() {
        val handle = draggingHandle
        if (handle == null || if (handle == Handle.CURSOR) !cursorHandleShown else !hasSelection) {
            dismissMagnifier()
            return
        }
        val caret = handleCaret(handle)
        val magnifier = magnifier ?: buildMagnifier().also { magnifier = it }
        if (caret == null) {
            if (magnifierShown) magnifier.update()
            return
        }
        val zoom = minOf(MAGNIFIER_ZOOM, magnifier.height.toFloat() / (caret.bottom - caret.top))
        if (magnifier.zoom != zoom) magnifier.zoom = zoom
        var left = caret.left
        var right = caret.right
        val other = if (handle == Handle.CURSOR) null else handleCaret(if (handle == Handle.START) Handle.END else Handle.START)
        if (other != null && other.top == caret.top) {
            if (handle == Handle.START) right = other.x else left = other.x
        }
        val reach = magnifier.width / zoom / 2
        if (magnifierTouchX < left - reach || magnifierTouchX > right + reach) {
            dismissMagnifier()
            return
        }
        magnifier.show(magnifierTouchX.coerceIn(left, maxOf(left, right)), (caret.top + caret.bottom) / 2f)
        magnifierShown = true
    }

    private fun dismissMagnifier() {
        if (magnifierShown) magnifier?.dismiss()
        magnifierShown = false
    }

    /** Places the magnifier again once the frame being drawn is on screen, so that it shows the text as it now is. */
    private fun refreshMagnifier() {
        if (draggingHandle == null || magnifierRefreshPosted) return
        magnifierRefreshPosted = true
        viewTreeObserver.registerFrameCommitCallback {
            magnifierRefreshPosted = false
            placeMagnifier()
        }
    }

    override fun performClick(): Boolean = super.performClick()

    // The gesture detector's tap handler calls performClick, where lint cannot see it.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) touchAbandoned = false
        if (touchAbandoned) return true
        if (document == null) return super.onTouchEvent(event)
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            lastToolType = event.getToolType(0)
            val top = thumbTop()
            if (event.x >= width - scrollbarTouchWidth && event.y in top - dp(16f)..top + thumbHeight + dp(16f) && scrollable()) {
                draggingThumb = true
                thumbGrab = event.y - top
            } else {
                draggingHandle = handleAt(event.x, event.y)
            }
            // A touch on the scrollbar's thumb or a selection handle is a drag, never a tap, and ends any run of taps. One on the
            // cursor's handle may yet be a tap, until it moves.
            val drags = draggingThumb || (draggingHandle != null && draggingHandle != Handle.CURSOR)
            val count = if (drags) 0.also { taps.cancel() } else taps.down(event.x, event.y, event.eventTime)
            if (draggingHandle == Handle.CURSOR) {
                // The later taps of a run land near the cursor the first tap placed, and so near its handle, and are taps.
                if (count > 1) {
                    draggingHandle = null
                } else {
                    cursorHandleDown = event.x to event.y
                    cursorHandleMoved = false
                    // It stays while the finger is on it, and for its full time once the finger lifts.
                    removeCallbacks(hideCursorHandleLater)
                }
            }
            // A finger on a handle stops a fling, as one anywhere else does through the gesture detector's onDown.
            if (draggingHandle != null) scroller.forceFinished(true)
        }
        if (draggingThumb) {
            scroller.forceFinished(true)
            jumpTo(Scrollbar.fractionAtThumbTop((event.y - thumbGrab).toDouble(), height, thumbHeight))
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                draggingThumb = false
                invalidate()
            }
            return true
        }
        if (draggingHandle == Handle.CURSOR) {
            // Only a touch that moves past the touch slop drags the cursor's handle, so that its touch area, which reaches over the
            // row below and any strip there, never swallows a tap.
            if (!cursorHandleMoved) {
                val (x, y) = cursorHandleDown
                val dx = event.x - x
                val dy = event.y - y
                if (dx * dx + dy * dy > touchSlop * touchSlop) {
                    cursorHandleMoved = true
                    taps.cancel()
                }
            }
            if (cursorHandleMoved) {
                dragHandle(event)
                if (action == MotionEvent.ACTION_MOVE) updateEdgeScroll()
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                endHandleDrag()
                // Unless typing or a selection hid it during the drag. Unlike `EditText`'s, a tap on it offers no Paste toolbar.
                if (cursorHandle) hideCursorHandleSoon()
                if (action == MotionEvent.ACTION_UP && !cursorHandleMoved) tap(event)
            }
            return true
        }
        if (draggingHandle != null) {
            dragHandle(event)
            if (action == MotionEvent.ACTION_MOVE) updateEdgeScroll()
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                endHandleDrag()
                actionMode?.hide(0L)
                actionMode?.invalidateContentRect() ?: startSelectionToolbar()
            } else {
                // The toolbar stays out of the way of the magnifier while the handle moves, as `EditText`'s does.
                actionMode?.hide(ActionMode.DEFAULT_HIDE_DURATION.toLong())
            }
            return true
        }
        return gestures.onTouchEvent(event)
    }

    /**
     * Ends a handle's drag: stops the text scrolling under it, hides the magnifier, and places the keyboard's window as it is
     * placed outside a drag.
     */
    private fun endHandleDrag(placeWindow: Boolean = true) {
        draggingHandle = null
        stopEdgeScroll()
        dismissMagnifier()
        if (placeWindow && document != null) moveWindowIfNeeded(setEditableSelection())
    }

    /** Whether the rest of the touch under way is ignored, since its handle's drag was ended by something other than the finger. */
    private var touchAbandoned = false

    /**
     * Ends a handle's drag that something other than the finger has ended, ignoring the rest of its touch, and placing the keyboard's
     * window unless [placeWindow] is false, as when the document is about to be replaced.
     */
    private fun abandonHandleDrag(placeWindow: Boolean = true) {
        if (draggingHandle == null) return
        endHandleDrag(placeWindow)
        touchAbandoned = true
    }

    /** Scrolls the text on at [velocity] pixels a second, positive towards the end, slowing until it stops. */
    internal fun fling(velocity: Int) {
        flingY = 0
        scroller.fling(0, 0, 0, velocity, 0, 0, Int.MIN_VALUE / 2, Int.MAX_VALUE / 2)
        postInvalidateOnAnimation()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val y = scroller.currY
            scrollByPixels(y - flingY)
            flingY = y
            postInvalidateOnAnimation()
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) {
            abandonHandleDrag()
            hideCursorHandle()
        }
        updateSnippetChip()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        draggingHandle = null
        stopEdgeScroll()
        dismissMagnifier()
        hideCursorHandle()
        actionMode?.finish()
        snippetChip?.finish()
        open?.position = position()
        super.onDetachedFromWindow()
    }

    // Measurement and debugging

    /** Logs the time from the first keyboard call since the last frame to the commit of the frame that shows its result. */
    private fun scheduleFrameLog() {
        if (pendingInput == null || frameCallbackRegistered) return
        frameCallbackRegistered = true
        viewTreeObserver.registerFrameCommitCallback {
            runeLog("interaction ${pendingInput?.replace(' ', '-')} ${formatMillis(SystemClock.elapsedRealtimeNanos() - pendingInputNanos)}")
            pendingInput = null
            frameCallbackRegistered = false
        }
    }

    /** The text of each block on screen, top to bottom, with the highlighting it was laid out with, for tests. */
    internal val textsOnScreen: List<CharSequence> get() = blocks.map { it.layout.text }

    /** The keyboard call the next interaction line is timed from, or null if none is, for tests. */
    internal val timedInput: String? get() = pendingInput

    /** Where in the document the keyboard's window starts, for tests. */
    internal val windowStart: Long get() = imeWindow.start

    /** Where a tap lands on the character at [offset]: at the caret before it, halfway down its row, or null off screen, for tests. */
    internal fun pointAt(offset: Long): Pair<Float, Float>? = caretAt(offset)?.let { it.x to (it.top + it.bottom) / 2f }

    /** Where the handle at the end of the selection that comes last is drawn, or null if it is not on screen, for tests. */
    internal fun endHandlePoint(): Pair<Float, Float>? {
        if (selectionStart == selectionEnd) return null
        return caretAt(maxOf(selectionStart, selectionEnd))?.let { it.x to it.bottom + 2 * handleRadius }
    }

    /** Where the handle at the start of the selection that comes first is drawn, or null if it is not on screen, for tests. */
    internal fun startHandlePoint(): Pair<Float, Float>? {
        if (selectionStart == selectionEnd) return null
        return caretAt(minOf(selectionStart, selectionEnd))?.let { it.x to it.bottom + 2 * handleRadius }
    }

    /** Where the cursor's handle is drawn, or null if it is not shown or not on screen, for tests. */
    internal fun cursorHandlePoint(): Pair<Float, Float>? = cursorHandleCaret()?.let { it.x to it.bottom + 2 * handleRadius }

    /** Whether a fling is moving the text, for tests. */
    internal val flinging: Boolean get() = !scroller.isFinished

    /** How high each row on screen is, top to bottom, for tests. */
    internal val rowHeightsOnScreen: List<Int> get() = blocks.flatMap { b ->
        (0 until b.layout.lineCount).map {
            b.layout.getLineBottom(it) -
                b.layout.getLineTop(it)
        }
    }

    /** The bytes of the row at the top of the view, for tests. */
    internal val topRow: LongRange?
        get() {
            val first = blocks.firstOrNull() ?: return null
            val row = first.layout.getLineForVertical((scrollPx - first.textTop).coerceAtLeast(0))
            val bytes = first.decoded.charToByte
            return first.start + bytes[first.layout.getLineStart(row)] until first.start + bytes[first.layout.getLineEnd(row)]
        }

    /** The line number shown beside each block on screen, top to bottom, or null beside one that shows none, for tests. */
    internal val numbersOnScreen: List<Long?>
        get() {
            var line = if (gutterDigits > 0) topLine else -1
            return blocks.map { block ->
                val shown = if (line >= 0 && block.startsLine) line + 1 else null
                if (line >= 0 && block.newline) line++
                shown
            }
        }

    /** Types [text] through the keyboard's connection, as a keyboard's commitText does, for the debug receiver. */
    fun typeAsKeyboard(text: String) {
        val connection = EditorInputConnection(this, imeEditable)
        connection.commitText(text, 1)
    }

    /** Puts the cursor at [offset], scrolling to show it, for the debug receiver. */
    fun moveCursorTo(offset: Long) {
        val doc = document ?: return
        moveCursor(offset.coerceIn(0, doc.length), extend = false)
    }

    /**
     * The editor's state, for the debug receiver: the version, the selection, the keyboard's window, the gutter's digits (marked ~
     * while sized by the document's bytes) and the top line's number, the highlighting, and the text at the cursor.
     */
    fun describe(): String {
        val doc = document ?: return "no document"
        val tree = doc.tree
        val around =
            reading("(not read)") {
                val from = maxOf(0, selectionEnd - 40)
                val to = minOf(tree.length, selectionEnd + 20)
                val before = String(tree.bytes(from, (selectionEnd - from).toInt()), Charsets.UTF_8)
                val after = String(tree.bytes(selectionEnd, (to - selectionEnd).toInt()), Charsets.UTF_8)
                "\"${before.replace("\n", "\\n")}|${after.replace("\n", "\\n")}\""
            }
        return "version=${doc.revision} length=${doc.length} pieces=${tree.pieceCount} cursor=$selectionEnd selection=$selectionStart..$selectionEnd " +
            "anchor=${anchor.start}/${anchor.row}/${anchor.pixel} window=${imeWindow.start}+${imeEditable.length} windowMoves=$windowMovesMade " +
            "gutter=$gutterDigits${if (gutterExact) "" else "~"} topLine=${if (topLine >= 0) topLine + 1 else "?"} " +
            "notReady=$pagesNotReady highlights=${open?.highlights() ?: "none"} text=$around"
    }
}

/** [bytes] in kilobytes, megabytes, or gigabytes, to one decimal place above a kilobyte: "256 KB", "2.1 GB". */
internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.1f GB", bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1L shl 20).toDouble())
    else -> "${(bytes + 1023) / 1024} KB"
}
