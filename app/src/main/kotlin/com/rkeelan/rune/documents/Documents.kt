package com.rkeelan.rune.documents

import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.readFully
import com.rkeelan.rune.runeLog
import java.io.IOException

/** Where to open a file: at its start, at a byte offset, or at the start of a zero-based line. */
sealed interface OpenAt {
    data object Start : OpenAt

    data class Offset(val offset: Long) : OpenAt

    data class Line(val line: Long) : OpenAt
}

/**
 * The documents open, most recently opened first, and the files opened before ([recents]). Opening reads the file's first screen
 * on [DocumentHost.io] before the document is listed, so that the editor shows text in its first frame. Called on the main thread.
 */
@Stable
class Documents(private val host: DocumentHost, val recents: Recents) {
    val open = mutableStateListOf<OpenDocument>()

    /** The file being opened, if one is. */
    var opening: DocumentFile? by mutableStateOf(null)
        private set

    /** Why the last file could not be opened, until another is. */
    var error: String? by mutableStateOf(null)
        private set

    fun find(key: String): OpenDocument? = open.firstOrNull { it.key == key }

    /**
     * Opens [file] at [at], and calls [onOpened] once its first screen has been read. A file already open is not opened again; it
     * moves to [at] if that is not its start.
     */
    fun open(file: DocumentFile, at: OpenAt = OpenAt.Start, onOpened: (OpenDocument) -> Unit) {
        find(file.key)?.let { document ->
            if (at is OpenAt.Offset) document.position = document.position.jumpingTo(at.offset)
            onOpened(document)
            return
        }
        if (opening?.key == file.key) return
        opening = file
        error = null
        val requested = SystemClock.elapsedRealtimeNanos()
        host.io.execute {
            val document =
                try {
                    val raw = file.open()
                    try {
                        val start = resolve(raw, at)
                        OpenDocument(file, host, raw, file.stamp(), start).also {
                            it.openedAt = requested
                            it.loadFirstScreen()
                        }
                    } catch (e: Exception) {
                        raw.close()
                        throw e
                    }
                } catch (e: IOException) {
                    failed(file, e)
                    null
                } catch (e: SecurityException) {
                    // A grant that has lapsed, as one from another app's "Open with" does when the app restarts.
                    failed(file, e)
                    null
                } catch (e: IllegalArgumentException) {
                    // A provider that no longer knows the document.
                    failed(file, e)
                    null
                } ?: return@execute
            // Also asks the provider for the name and location here, off the main thread, before Home and the recent files show them.
            runeLog(
                "opened ${file.name} in ${file.location} size=${document.document.length} ms=${(SystemClock.elapsedRealtimeNanos() - requested) / 1_000_000}",
            )
            host.main.post {
                if (opening?.key == file.key) opening = null
                open.add(0, document)
                recents.opened(file)
                document.startIndex()
                onOpened(document)
            }
        }
    }

    private fun failed(file: DocumentFile, e: Exception) {
        runeLog("could not open ${file.key}: $e")
        host.main.post {
            if (opening?.key == file.key) opening = null
            error = "Could not open ${file.name}: ${e.message ?: e::class.java.simpleName}"
        }
    }

    /** Takes [document] off the list, keeping it whole so that [undoClose] can bring it back until [finishClose]. */
    fun close(document: OpenDocument): Int {
        val index = open.indexOf(document)
        if (index >= 0) open.removeAt(index)
        return index
    }

    /** Puts [document], closed with [close], back where it was. */
    fun undoClose(document: OpenDocument, index: Int) {
        if (document !in open) open.add(index.coerceIn(0, open.size), document)
    }

    /** Closes [document]'s file and deletes its private copies, unless it has been brought back. */
    fun finishClose(document: OpenDocument) {
        if (document in open) return
        runeLog("closed ${document.name}")
        document.release()
    }

    /** Checks each open document's file for changes made elsewhere, as on returning to the foreground. */
    fun checkForChanges() = open.forEach { it.checkForChanges() }

    fun dismissError() {
        error = null
    }

    private companion object {
        /** The byte offset [at] names in [source]. A line is found by counting newlines from the start, off the main thread. */
        fun resolve(source: ByteSource, at: OpenAt): Long = when (at) {
            OpenAt.Start -> 0L

            is OpenAt.Offset -> at.offset.coerceIn(0, source.size)

            is OpenAt.Line -> {
                var remaining = at.line
                var position = 0L
                val chunk = ByteArray(1 shl 20)
                var found = if (remaining <= 0) 0L else -1L
                while (found < 0 && position < source.size) {
                    val n = minOf(chunk.size.toLong(), source.size - position).toInt()
                    readFully(source, position, chunk, 0, n)
                    for (i in 0 until n) {
                        if (chunk[i] == '\n'.code.toByte() && --remaining == 0L) {
                            found = position + i + 1
                            break
                        }
                    }
                    position += n
                }
                if (found < 0) source.size else found
            }
        }
    }
}
