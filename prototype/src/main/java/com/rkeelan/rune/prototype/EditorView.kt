package com.rkeelan.rune.prototype

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextWatcher
import android.util.Log
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.OverScroller
import androidx.core.graphics.withTranslation
import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.ImeWindow
import com.rkeelan.rune.core.ImeWindowPolicy
import com.rkeelan.rune.core.Utf8
import kotlin.math.roundToLong

private const val TAG = "RuneEditor"
internal const val TAG_METRICS = "RuneMetrics"

// The most bytes laid out as one block. A longer line is shown as several blocks, so that a line of any length lays out quickly.
private const val MAX_BLOCK = 8192
private const val NEWLINE = '\n'.code.toByte()
private const val REBASE_DELAY_MILLIS = 400L

// Enable with `adb shell setprop log.tag.RuneWatch DEBUG`.
private const val TAG_WATCH = "RuneWatch"

/** A laid-out run of the document from [start] until [end]: a whole line, or part of a long one. [newline] if it ends with one. */
private class Block(val start: Long, val end: Long, val decoded: Utf8.Decoded, val newline: Boolean, val layout: StaticLayout) {
    val textBytes: Int get() = decoded.charToByte.last()
    val height: Int get() = layout.height
}

/**
 * A text editor for documents of any size. It lays out only the blocks on screen, keeps its scroll position as the first visible
 * block and a pixel offset into it rather than as an absolute pixel position, and gives the IME a window of text around the
 * cursor instead of the whole document.
 */
class EditorView(context: Context) : View(context) {
    private val metrics = resources.displayMetrics
    private val textPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, metrics)
            color = Color.BLACK
        }
    private val rowHeight = textPaint.getFontMetricsInt(null)
    private val padding = (8 * metrics.density).toInt()
    private val scrollbarWidth = (6 * metrics.density)
    private val scrollbarTouchWidth = (40 * metrics.density)
    private val thumbHeight = (56 * metrics.density)
    private val caretPaint = Paint().apply { color = Color.rgb(0x1a, 0x73, 0xe8) }
    private val selectionPaint = Paint().apply { color = Color.rgb(0xc6, 0xda, 0xfc) }
    private val scrollbarPaint = Paint().apply { color = Color.argb(0x80, 0x60, 0x60, 0x60) }
    private val selectionPath = Path()

    private val imm = context.getSystemService(InputMethodManager::class.java)
    private val layoutCache = LruCache<String, StaticLayout>(256)
    private val scroller = OverScroller(context)
    private var flingY = 0

    var document: Document? = null
        private set

    /** Shown on the status line: how far the line index has got, or how many lines there are. */
    var indexStatus = ""
        set(value) {
            field = value
            notifyStatus()
        }
    var onStatus: (String) -> Unit = {}

    // The blocks on screen, top to bottom, and how far the first is scrolled above the top of the view.
    private val blocks = ArrayDeque<Block>()
    private var scrollPx = 0

    // The selection in document bytes. [selectionEnd] is the end that moves, and is the cursor when the selection is empty.
    private var selectionStart = 0L
    private var selectionEnd = 0L

    var imePolicy = ImeWindowPolicy()
    var rebaseDelayMillis = REBASE_DELAY_MILLIS
    private var imeWindow = ImeWindow(0)
    internal var imeEditable: Editable = SpannableStringBuilder()
        private set
    private var muteWatcher = false
    private val reported = IntArray(4) { -2 }
    internal var extractedTextToken = -1
    var rebaseCount = 0
        private set

    private var draggingThumb = false
    private var lastToolType = MotionEvent.TOOL_TYPE_FINGER

    // Keystroke-to-frame latency: the first input since the last frame, and when it arrived.
    private var pendingInput: String? = null
    private var pendingInputNanos = 0L
    private var frameCallbackRegistered = false
    private var firstTextFrameLogged = true
    var openedAtNanos = 0L
    var onFirstTextFrame: () -> Unit = {}

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    private val textWidth: Int get() = maxOf(1, width - 2 * padding - scrollbarTouchWidth.toInt() / 2)

    fun setDocument(document: Document) {
        this.document = document
        selectionStart = 0
        selectionEnd = 0
        layoutCache.evictAll()
        firstTextFrameLogged = false
        rebuild(0, 0)
        rebase()
        notifyStatus()
    }

    // Blocks

    private fun layoutFor(text: String): StaticLayout = layoutCache.get(text) ?: StaticLayout.Builder
        .obtain(text, 0, text.length, textPaint, textWidth)
        .setIncludePad(false)
        .build()
        .also { layoutCache.put(text, it) }

    private fun makeBlock(start: Long, end: Long, bytes: ByteArray, from: Int, to: Int, newline: Boolean): Block {
        val decoded = Utf8.decode(bytes, from, to)
        return Block(start, end, decoded, newline, layoutFor(decoded.text))
    }

    /** The block that starts at [start]: up to and including the next newline, or [MAX_BLOCK] bytes of a longer line. */
    private fun blockAt(start: Long): Block? {
        val tree = document!!.tree
        val length = tree.length
        if (start > length) return null
        if (start == length) {
            // The empty last line after a final newline, or of an empty document.
            if (length > 0 && tree.byteAt(length - 1) != NEWLINE) return null
            return makeBlock(start, start, ByteArray(0), 0, 0, false)
        }
        val n = minOf(MAX_BLOCK + 1L, length - start).toInt()
        val bytes = tree.bytes(start, n)
        val newline = bytes.indexOf(NEWLINE)
        if (newline >= 0) return makeBlock(start, start + newline + 1, bytes, 0, newline, true)
        if (start + n == length && n <= MAX_BLOCK) return makeBlock(start, length, bytes, 0, n, false)
        var cut = MAX_BLOCK
        while (cut > 0 && Utf8.isContinuation(bytes[cut])) cut--
        return makeBlock(start, start + cut, bytes, 0, cut, false)
    }

    /** The block that ends at [end], which is greater than zero. */
    private fun blockBefore(end: Long): Block {
        val tree = document!!.tree
        val lookback = minOf(end, MAX_BLOCK + 1L).toInt()
        val base = end - lookback
        val bytes = tree.bytes(base, lookback)
        val newline = bytes[lookback - 1] == NEWLINE
        val textEnd = if (newline) lookback - 1 else lookback
        var i = textEnd - 1
        while (i >= 0 && bytes[i] != NEWLINE) i--
        var from =
            when {
                i >= 0 -> i + 1
                base == 0L -> 0
                else -> maxOf(0, textEnd - MAX_BLOCK)
            }
        while (from < textEnd && Utf8.isContinuation(bytes[from])) from++
        return makeBlock(base + from, end, bytes, from, textEnd, newline)
    }

    private fun isFinal(block: Block) = block.end == document!!.tree.length && !block.newline

    /** Where to start laying out to show [offset]: its line's start, or [offset] itself within a line too long to scan back over. */
    private fun lineStartFor(offset: Long): Long {
        val tree = document!!.tree
        val limit = offset - MAX_BLOCK
        val newline = tree.lastIndexOf(NEWLINE, offset, maxOf(0, limit))
        if (newline >= 0) return newline + 1
        if (limit <= 0) return 0
        var start = offset
        while (start > 0 && start < tree.length && Utf8.isContinuation(tree.byteAt(start))) start--
        return start
    }

    private fun rebuild(start: Long, offsetPx: Int) {
        blocks.clear()
        if (width == 0 || document == null) return
        blockAt(start)?.let { blocks.addLast(it) } ?: blocks.addLast(blockBefore(start))
        scrollPx = offsetPx
        normalise()
        if (!firstTextFrameLogged && blocks.isNotEmpty()) {
            firstTextFrameLogged = true
            viewTreeObserver.registerFrameCommitCallback {
                val ms = (SystemClock.elapsedRealtimeNanos() - openedAtNanos) / 1e6
                Log.i(TAG_METRICS, "firstTextFrame msSinceOpen=%.1f".format(ms))
                onFirstTextFrame()
            }
        }
        invalidate()
    }

    /** Adds and drops blocks so that they cover the view, and keeps [scrollPx] within the first block. */
    private fun normalise() {
        if (blocks.isEmpty()) return
        while (scrollPx < 0) {
            val first = blocks.first()
            if (first.start == 0L) {
                scrollPx = 0
                break
            }
            val block = blockBefore(first.start)
            blocks.addFirst(block)
            scrollPx += block.height
        }
        var total = blocks.sumOf { it.height }
        while (total - scrollPx < height) {
            val last = blocks.last()
            if (isFinal(last)) break
            val next = blockAt(last.end) ?: break
            blocks.addLast(next)
            total += next.height
        }
        while (blocks.size > 1 && scrollPx >= blocks.first().height) {
            val first = blocks.removeFirst()
            scrollPx -= first.height
            total -= first.height
        }
        // Scrolling stops with the last line at the top of the view.
        if (blocks.size == 1 && isFinal(blocks.first())) scrollPx = minOf(scrollPx, maxOf(0, blocks.first().height - rowHeight))
        while (blocks.size > 1 && total - blocks.last().height - scrollPx >= height) total -= blocks.removeLast().height
    }

    fun scrollByPixels(dy: Int) {
        if (document == null || blocks.isEmpty()) return
        val before = blocks.first().start to scrollPx
        scrollPx += dy
        normalise()
        if (before == blocks.first().start to scrollPx) scroller.forceFinished(true)
        invalidate()
    }

    /** Shows the part of the document at [fraction] of the way through, by line once lines are counted and by byte until then. */
    fun jumpTo(fraction: Float) {
        val tree = document?.tree ?: return
        val f = fraction.coerceIn(0f, 1f)
        val lines = tree.lineCount
        val target =
            if (lines != null) {
                // In doubles: a float has too few digits to name every one of tens of millions of lines.
                tree.lineStart((f.toDouble() * (lines - 1)).roundToLong().coerceIn(0, lines - 1))
            } else {
                lineStartFor((f.toDouble() * tree.length).toLong())
            }
        rebuild(target, 0)
        // At the very end, show a screenful rather than just the last line.
        if (f >= 1f) scrollByPixels(-(height - 2 * rowHeight))
        notifyStatus()
    }

    /** Shows the part of the document at byte [offset], and puts the cursor there. */
    fun jumpToOffset(offset: Long) {
        val tree = document?.tree ?: return
        val target = offset.coerceIn(0, tree.length)
        rebuild(lineStartFor(target), 0)
        moveCursor(target, extend = false)
    }

    private fun scrollFraction(): Float {
        val tree = document?.tree ?: return 0f
        val first = blocks.firstOrNull() ?: return 0f
        val lines = tree.lineCount
        return if (lines != null && lines > 1) {
            (tree.lineOf(first.start).toDouble() / (lines - 1)).toFloat()
        } else {
            (first.start.toDouble() / maxOf(1L, tree.length)).toFloat()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) layoutCache.evictAll()
        if (document != null) {
            rebuild(blocks.firstOrNull()?.start ?: lineStartFor(selectionEnd), scrollPx)
            ensureCursorVisible()
        }
    }

    // Drawing

    private fun contains(block: Block, offset: Long): Boolean {
        val textEnd = block.start + block.textBytes
        return offset >= block.start && (offset < textEnd || (offset == textEnd && (block.newline || isFinal(block))))
    }

    override fun onDraw(canvas: Canvas) {
        // Compose's host does not clip this view, so a fill or a block partly above the top would paint over the chrome.
        canvas.clipRect(0, 0, width, height)
        canvas.drawColor(Color.WHITE)
        if (document == null) return
        val selMin = minOf(selectionStart, selectionEnd)
        val selMax = maxOf(selectionStart, selectionEnd)
        var y = -scrollPx
        for (block in blocks) {
            if (y >= height) break
            canvas.withTranslation(padding.toFloat(), y.toFloat()) {
                if (selMin != selMax && selMax > block.start && selMin <= block.start + block.textBytes) {
                    val from = block.decoded.charAt((maxOf(selMin, block.start) - block.start).toInt())
                    val to = block.decoded.charAt((minOf(selMax, block.start + block.textBytes) - block.start).toInt())
                    selectionPath.reset()
                    block.layout.getSelectionPath(from, to, selectionPath)
                    drawPath(selectionPath, selectionPaint)
                }
                block.layout.draw(this)
                if (selMin == selMax && contains(block, selectionEnd)) {
                    val ch = block.decoded.charAt((selectionEnd - block.start).toInt())
                    val line = block.layout.getLineForOffset(ch)
                    val x = block.layout.getPrimaryHorizontal(ch)
                    drawRect(x - 1, block.layout.getLineTop(line).toFloat(), x + 2, block.layout.getLineBottom(line).toFloat(), caretPaint)
                }
            }
            y += block.height
        }
        val top = scrollFraction() * (height - thumbHeight)
        canvas.drawRect(width - scrollbarWidth, top, width.toFloat(), top + thumbHeight, scrollbarPaint)
    }

    // Positions

    /** The top of the row holding [offset] and its x, relative to the view, or null if it is not on screen. */
    private fun caretPosition(offset: Long): Pair<Float, Int>? {
        var y = -scrollPx
        for (block in blocks) {
            if (contains(block, offset)) {
                val ch = block.decoded.charAt((offset - block.start).toInt())
                val line = block.layout.getLineForOffset(ch)
                return block.layout.getPrimaryHorizontal(ch) + padding to y + block.layout.getLineTop(line)
            }
            y += block.height
        }
        return null
    }

    private fun offsetAt(x: Float, y: Float): Long? {
        var top = -scrollPx
        for (block in blocks) {
            if (y < top + block.height) {
                val line = block.layout.getLineForVertical((y - top).toInt().coerceAtLeast(0))
                val ch = block.layout.getOffsetForHorizontal(line, x - padding)
                return block.start + block.decoded.charToByte[ch]
            }
            top += block.height
        }
        return blocks.lastOrNull()?.let { it.start + it.textBytes }
    }

    private fun ensureCursorVisible() {
        if (blocks.isEmpty()) return
        val position = caretPosition(selectionEnd)
        if (position == null) {
            val above = selectionEnd < blocks.first().start
            rebuild(lineStartFor(selectionEnd), 0)
            if (!above) scrollByPixels(-(height - 2 * rowHeight))
            val again = caretPosition(selectionEnd) ?: return
            scrollIntoView(again.second)
            return
        }
        scrollIntoView(position.second)
    }

    private fun scrollIntoView(rowTop: Int) {
        if (rowTop < 0) {
            scrollByPixels(rowTop)
        } else if (rowTop + rowHeight > height) {
            scrollByPixels(rowTop + rowHeight - height)
        }
    }

    private fun previousCharStart(offset: Long): Long {
        val tree = document!!.tree
        var p = offset - 1
        while (p > 0 && Utf8.isContinuation(tree.byteAt(p))) p--
        return maxOf(0, p)
    }

    private fun nextCharStart(offset: Long): Long {
        val tree = document!!.tree
        var p = offset + 1
        while (p < tree.length && Utf8.isContinuation(tree.byteAt(p))) p++
        return minOf(tree.length, p)
    }

    // Editing

    /** Replaces start until end with [text] on behalf of the view itself (keys, undo), keeping the IME's window in step. */
    private fun replaceRange(start: Long, end: Long, text: String) {
        val doc = document ?: return
        val bytes = text.toByteArray()
        val windowStart = imeWindow.toWindow(imeEditable, start)
        val windowEnd = imeWindow.toWindow(imeEditable, end)
        doc.replace(start, end - start, bytes, selectionEnd)
        selectionStart = start + bytes.size
        selectionEnd = selectionStart
        var inWindow = windowStart >= 0 && windowEnd >= 0
        if (inWindow) {
            muteWatcher = true
            imeEditable.replace(windowStart, windowEnd, text)
            muteWatcher = false
            inWindow = setEditableSelection()
        }
        onDocumentChanged(start, end - start, bytes.size.toLong())
        afterChange(rebaseNow = !inWindow)
    }

    private fun replaceSelection(text: String) = replaceRange(minOf(selectionStart, selectionEnd), maxOf(selectionStart, selectionEnd), text)

    /** Keeps the first visible block in place across an edit at [start] that replaced [oldLength] bytes with [newLength]. */
    private fun onDocumentChanged(start: Long, oldLength: Long, newLength: Long) {
        val first = blocks.firstOrNull() ?: return
        var anchor =
            when {
                first.start >= start + oldLength -> first.start + newLength - oldLength
                first.start <= start -> first.start
                else -> start
            }
        val tree = document!!.tree
        anchor = anchor.coerceIn(0, tree.length)
        if (anchor > 0 && tree.byteAt(anchor - 1) != NEWLINE) anchor = lineStartFor(anchor)
        rebuild(anchor, scrollPx)
    }

    private fun afterChange(rebaseNow: Boolean) {
        ensureCursorVisible()
        if (rebaseNow) rebase() else syncImeSelection()
        scheduleLatencyLog()
        notifyStatus()
        invalidate()
    }

    private fun moveCursor(to: Long, extend: Boolean) {
        selectionEnd = to
        if (!extend) selectionStart = to
        BaseInputConnection.removeComposingSpans(imeEditable)
        val inWindow = setEditableSelection()
        afterChange(rebaseNow = !inWindow)
    }

    fun undo() {
        val doc = document ?: return
        val cursor = doc.undo(selectionEnd) ?: return
        afterHistoryStep(cursor)
    }

    fun redo() {
        val doc = document ?: return
        val cursor = doc.redo(selectionEnd) ?: return
        afterHistoryStep(cursor)
    }

    private fun afterHistoryStep(cursor: Long) {
        val tree = document!!.tree
        selectionEnd = cursor.coerceIn(0, tree.length)
        selectionStart = selectionEnd
        rebuild(lineStartFor((blocks.firstOrNull()?.start ?: 0).coerceAtMost(tree.length)), scrollPx)
        afterChange(rebaseNow = true)
    }

    // The IME's window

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
                if (muteWatcher) return
                if (s !== imeEditable) {
                    Log.w(TAG_IC, "change to a stale window ignored")
                    return
                }
                val bytes = s.subSequence(start, start + count).toString().toByteArray()
                // The stack names the InputConnection call that made the change, including any this view does not log itself.
                if (Log.isLoggable(TAG_WATCH, Log.DEBUG)) Log.d(TAG_WATCH, "window change at $start: -$before +$count", Throwable())
                document?.replace(byteStart, byteLength, bytes, selectionEnd)
                onDocumentChanged(byteStart, byteLength, bytes.size.toLong())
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

    /** Called once the IME has finished a change to the window. */
    internal fun onImeEditsDone() {
        val e = imeEditable
        val start = Selection.getSelectionStart(e)
        val end = Selection.getSelectionEnd(e)
        if (start >= 0 && end >= 0) {
            selectionStart = imeWindow.toDocument(e, start)
            selectionEnd = imeWindow.toDocument(e, end)
        }
        ensureCursorVisible()
        scheduleLatencyLog()
        notifyStatus()
        invalidate()
        syncImeSelection()
    }

    private fun needsRebase(): Boolean {
        val e = imeEditable
        return imePolicy.needsRebase(
            Selection.getSelectionStart(e),
            Selection.getSelectionEnd(e),
            e.length,
            imeWindow,
            Utf8.length(e),
            document?.length ?: 0,
        )
    }

    private val deferredRebase =
        Runnable {
            if (BaseInputConnection.getComposingSpanStart(imeEditable) < 0 && needsRebase()) rebase()
        }

    private fun syncImeSelection() {
        reportSelection()
        removeCallbacks(deferredRebase)
        // Moving the window restarts input, which ends a composition and drops any call the IME has in flight. Gboard rarely
        // composes: it corrects a word by deleting it and committing the correction in two calls, which a restart between them
        // would split. So a move waits until the IME has been quiet for a moment.
        if (needsRebase()) {
            if (rebaseDelayMillis > 0) postDelayed(deferredRebase, rebaseDelayMillis) else deferredRebase.run()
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
            Log.d(TAG_IC, "updateSelection ${values.joinToString(" ")}")
            imm.updateSelection(this, values[0], values[1], values[2], values[3])
        }
        if (extractedTextToken >= 0) imm.updateExtractedText(this, extractedTextToken, extractedText())
    }

    /** Moves the IME's window to centre on the cursor, and restarts input so that the IME reads it afresh. */
    private fun rebase() {
        val tree = document?.tree ?: return
        removeCallbacks(deferredRebase)
        val span = imePolicy.span(selectionEnd, tree.length) { tree.byteAt(it) }
        val start = span.first
        val length = (span.last + 1 - span.first).toInt()
        val text = String(tree.bytes(start, length), Charsets.UTF_8)
        val oldStart = imeWindow.start
        imeWindow = ImeWindow(start)
        imeEditable =
            SpannableStringBuilder(text).also {
                it.setSpan(watcher, 0, it.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
            }
        setEditableSelection()
        reported.fill(-2)
        extractedTextToken = -1
        rebaseCount++
        Log.i(TAG_IC, "rebase window $oldStart -> $start (${text.length} chars) cursor=$selectionEnd; restartInput")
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
            android.R.id.selectAll -> {
                // Selecting a whole multi-gigabyte document is legal; the IME's window then holds only the end with the cursor.
                selectionStart = 0
                selectionEnd = document?.length ?: 0
                val inWindow = setEditableSelection()
                afterChange(rebaseNow = !inWindow)
            }

            else -> return false
        }
        return true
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
        // Gboard shows its handwriting toolbar instead of the keyboard if it believes a stylus focused the editor.
        outAttrs.initialToolType = lastToolType
        Log.d(
            TAG_IC,
            "onCreateInputConnection window=${imeWindow.start} sel=${outAttrs.initialSelStart},${outAttrs.initialSelEnd} tool=$lastToolType",
        )
        return EditorInputConnection(this, imeEditable)
    }

    // Keys

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val doc = document ?: return super.onKeyDown(keyCode, event)
        val shift = event.isShiftPressed
        val selMin = minOf(selectionStart, selectionEnd)
        val selMax = maxOf(selectionStart, selectionEnd)
        Log.d(TAG, "onKeyDown ${KeyEvent.keyCodeToString(keyCode)} shift=$shift")
        when (keyCode) {
            KeyEvent.KEYCODE_DEL -> {
                if (selMin != selMax) {
                    replaceRange(selMin, selMax, "")
                } else if (selectionEnd > 0) {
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

            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                replaceSelection("\n")
            }

            KeyEvent.KEYCODE_DPAD_LEFT -> {
                moveCursor(if (selMin != selMax && !shift) selMin else previousCharStart(selectionEnd), shift)
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                moveCursor(if (selMin != selMax && !shift) selMax else nextCharStart(selectionEnd), shift)
            }

            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                moveVertically(if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1, shift)
            }

            KeyEvent.KEYCODE_MOVE_HOME -> {
                moveCursor(lineStartFor(selectionEnd), shift)
            }

            KeyEvent.KEYCODE_MOVE_END -> {
                val newline = doc.tree.indexOf(NEWLINE, selectionEnd, selectionEnd + MAX_BLOCK)
                moveCursor(if (newline >= 0) newline else minOf(doc.length, selectionEnd + MAX_BLOCK), shift)
            }

            KeyEvent.KEYCODE_Z if event.isCtrlPressed -> {
                undo()
            }

            KeyEvent.KEYCODE_Y if event.isCtrlPressed -> {
                redo()
            }

            else -> {
                val c = event.unicodeChar
                if (c == 0 || event.isCtrlPressed) return super.onKeyDown(keyCode, event)
                replaceSelection(String(Character.toChars(c)))
            }
        }
        return true
    }

    private fun moveVertically(direction: Int, extend: Boolean) {
        ensureCursorVisible()
        var position = caretPosition(selectionEnd) ?: return
        var targetY = position.second + direction * rowHeight + rowHeight / 2
        if (targetY < 0 || targetY >= height) {
            scrollByPixels(direction * rowHeight)
            position = caretPosition(selectionEnd) ?: return
            targetY = position.second + direction * rowHeight + rowHeight / 2
        }
        val target = offsetAt(position.first, targetY.toFloat()) ?: return
        moveCursor(target, extend)
    }

    // Touch

    private val gestures =
        GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean {
                    scroller.forceFinished(true)
                    return true
                }

                override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                    scrollByPixels(distanceY.toInt())
                    return true
                }

                override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                    flingY = 0
                    scroller.fling(0, 0, 0, -velocityY.toInt(), 0, 0, Int.MIN_VALUE / 2, Int.MAX_VALUE / 2)
                    postInvalidateOnAnimation()
                    return true
                }

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    performClick()
                    val offset = offsetAt(e.x, e.y) ?: return true
                    requestFocus()
                    moveCursor(offset, extend = false)
                    imm.showSoftInput(this@EditorView, 0)
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    val offset = offsetAt(e.x, e.y) ?: return
                    selectWordAt(offset)
                }
            },
        )

    private fun selectWordAt(offset: Long) {
        val tree = document?.tree ?: return
        val from = maxOf(0, offset - 64)
        val bytes = tree.bytes(from, minOf(128L, tree.length - from).toInt())
        val word = { b: Byte -> b.toInt().toChar().isLetterOrDigit() || b < 0 }
        var start = (offset - from).toInt()
        var end = start
        while (start > 0 && word(bytes[start - 1])) start--
        while (end < bytes.size && word(bytes[end])) end++
        selectionStart = from + start
        selectionEnd = from + end
        BaseInputConnection.removeComposingSpans(imeEditable)
        val inWindow = setEditableSelection()
        afterChange(rebaseNow = !inWindow)
    }

    override fun performClick(): Boolean = super.performClick()

    // The gesture detector's tap handler calls performClick, where lint cannot see it.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (document == null) return super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) lastToolType = event.getToolType(0)
        if (event.actionMasked == MotionEvent.ACTION_DOWN && event.x >= width - scrollbarTouchWidth) draggingThumb = true
        if (draggingThumb) {
            scroller.forceFinished(true)
            jumpTo((event.y - thumbHeight / 2) / (height - thumbHeight))
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                draggingThumb = false
                logMemory("after scrollbar drag to ${blocks.firstOrNull()?.start}")
            }
            return true
        }
        return gestures.onTouchEvent(event)
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val y = scroller.currY
            scrollByPixels(y - flingY)
            flingY = y
            postInvalidateOnAnimation()
        }
    }

    // Measurement

    internal fun markInput(op: String) {
        if (pendingInput == null) {
            pendingInput = op
            pendingInputNanos = SystemClock.elapsedRealtimeNanos()
        }
    }

    /** Logs the document around the cursor, so that tests can check an edit's result without a screenshot. */
    private fun logDocument() {
        val tree = document?.tree ?: return
        val from = maxOf(0, selectionEnd - 40)
        val to = minOf(tree.length, selectionEnd + 20)
        val before = String(tree.bytes(from, (selectionEnd - from).toInt()), Charsets.UTF_8)
        val after = String(tree.bytes(selectionEnd, (to - selectionEnd).toInt()), Charsets.UTF_8)
        val sel = if (selectionStart != selectionEnd) " selection=$selectionStart..$selectionEnd" else ""
        Log.d("RuneDoc", "cursor=$selectionEnd$sel \"${before.replace("\n", "\\n")}|${after.replace("\n", "\\n")}\"")
    }

    private fun scheduleLatencyLog() {
        logDocument()
        if (pendingInput == null || frameCallbackRegistered) return
        frameCallbackRegistered = true
        viewTreeObserver.registerFrameCommitCallback {
            val ms = (SystemClock.elapsedRealtimeNanos() - pendingInputNanos) / 1e6
            Log.i(TAG_METRICS, "latency op=$pendingInput ms=%.2f".format(ms))
            pendingInput = null
            frameCallbackRegistered = false
        }
    }

    fun logMemory(label: String) {
        val runtime = Runtime.getRuntime()
        val heap = (runtime.totalMemory() - runtime.freeMemory()) / 1024
        val pss = android.os.Debug.getPss()
        Log.i(TAG_METRICS, "memory $label heapUsedKb=$heap pssKb=$pss")
    }

    private var statusPosted = false

    private fun notifyStatus() {
        if (statusPosted) return
        statusPosted = true
        postDelayed({
            statusPosted = false
            val doc = document ?: return@postDelayed
            val tree = doc.tree
            val cache = doc.buffers.original?.cache
            val line = tree.lineCount?.let { " line ${tree.lineOf(selectionEnd) + 1}/$it" } ?: ""
            onStatus(
                "%.1f MB · %d pieces · cursor %d%s · %s · window %d (%d rebases) · cache %d/%d"
                    .format(
                        tree.length / 1e6,
                        tree.pieceCount,
                        selectionEnd,
                        line,
                        indexStatus,
                        imeWindow.start,
                        rebaseCount,
                        cache?.hits ?: 0,
                        cache?.misses ?: 0,
                    ),
            )
        }, 100)
    }

    fun onLineIndexReady() {
        document?.onLineIndexReady()
        notifyStatus()
        invalidate()
    }
}
