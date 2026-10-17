package com.rkeelan.rune.prototype

import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.rkeelan.rune.core.Buffers
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.FileChannelByteSource
import com.rkeelan.rune.core.ImeWindowPolicy
import com.rkeelan.rune.core.LineIndex
import com.rkeelan.rune.core.OriginalBuffer
import com.rkeelan.rune.core.PageCache
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import kotlin.concurrent.thread

/**
 * Hosts the editor. Opens a file chosen with the system picker, or the file at the `path` extra, for scripting:
 * `am start -n com.rkeelan.rune.prototype/.MainActivity --es path /sdcard/Download/rune-test/10mb.md`. The extras
 * `imeRadius` and `imeMargin` (ints) size the IME's window, to make it move more often under test, and `imeRebaseDelay` (a long,
 * in milliseconds, 0 for at once) sets how long the IME must be quiet before the window moves. `offset` (a long) opens the file
 * at that byte.
 */
class MainActivity : ComponentActivity() {
    private lateinit var editor: EditorView
    private var status by mutableStateOf("No file open")

    private var source: ByteSource? = null
    private var openedPath: String? = null
    private var openedUri: Uri? = null

    @Volatile
    private var indexCancelled = false

    private val openDocument =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(::openUri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sinceStart = SystemClock.uptimeMillis() - Process.getStartUptimeMillis()
        Log.i(TAG_METRICS, "onCreate msSinceProcessStart=$sinceStart")
        editor = EditorView(this)
        editor.onStatus = { status = it }
        editor.onFirstTextFrame = {
            Log.i(TAG_METRICS, "firstTextFrame msSinceProcessStart=${SystemClock.uptimeMillis() - Process.getStartUptimeMillis()}")
            editor.logMemory("after first frame")
        }
        val radius = intent.getIntExtra("imeRadius", 0)
        val margin = intent.getIntExtra("imeMargin", 0)
        if (radius > 0 && margin > 0) editor.imePolicy = ImeWindowPolicy(radius, margin)
        editor.rebaseDelayMillis = intent.getLongExtra("imeRebaseDelay", editor.rebaseDelayMillis)

        setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    Row {
                        TextButton(onClick = { openDocument.launch(arrayOf("text/*", "application/octet-stream")) }) { Text("Open") }
                        TextButton(onClick = { editor.undo() }) { Text("Undo") }
                        TextButton(onClick = { editor.redo() }) { Text("Redo") }
                        TextButton(onClick = ::save) { Text("Save") }
                    }
                    Text(status, fontSize = 11.sp, lineHeight = 13.sp, modifier = Modifier.padding(horizontal = 8.dp))
                    if (intent.getBooleanExtra("control", false)) {
                        // A stock EditText, to compare what Gboard does in a field it knows with what it does in the editor.
                        AndroidView(factory = { EditText(it).apply { hint = "Control EditText" } }, modifier = Modifier.fillMaxWidth())
                    }
                    AndroidView(factory = { editor }, modifier = Modifier.weight(1f).fillMaxWidth())
                }
            }
        }
        intent.getStringExtra("path")?.let(::openPath)
        val offset = intent.getLongExtra("offset", -1)
        // After the first layout, which is when the editor learns its width.
        if (offset >= 0) editor.post { editor.jumpToOffset(offset) }
    }

    private fun openPath(path: String) {
        val opened = SystemClock.elapsedRealtimeNanos()
        try {
            open(FileChannelByteSource.open(Paths.get(path)), opened)
            openedPath = path
            openedUri = null
        } catch (e: Exception) {
            Log.e(TAG_METRICS, "Could not open $path", e)
            status = "Could not open $path: $e"
        }
    }

    private fun openUri(uri: Uri) {
        val opened = SystemClock.elapsedRealtimeNanos()
        try {
            val pfd = checkNotNull(contentResolver.openFileDescriptor(uri, "r")) { "No descriptor for $uri" }
            val channel = FileInputStream(pfd.fileDescriptor).channel
            open(FileChannelByteSource(channel, pfd.statSize, onClose = pfd::close), opened)
            openedUri = uri
            openedPath = null
        } catch (e: Exception) {
            Log.e(TAG_METRICS, "Could not open $uri", e)
            status = "Could not open $uri: $e"
        }
    }

    private fun open(newSource: ByteSource, openedAtNanos: Long) {
        indexCancelled = true
        source?.close()
        source = newSource
        val original = OriginalBuffer(PageCache(newSource))
        val document = Document(Buffers(original))
        Log.i(TAG_METRICS, "open size=${newSource.size}")
        editor.openedAtNanos = openedAtNanos
        editor.setDocument(document)
        startIndex(newSource, original)
    }

    private fun startIndex(source: ByteSource, original: OriginalBuffer) {
        indexCancelled = false
        val size = source.size
        thread(name = "line-index", priority = Thread.MIN_PRIORITY) {
            val started = SystemClock.elapsedRealtime()
            var lastReport = 0L
            val index =
                try {
                    LineIndex.build(source, progress = { done ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastReport > 250) {
                            lastReport = now
                            runOnUiThread { editor.indexStatus = "indexing ${done * 100 / maxOf(1, size)}%" }
                        }
                    }, cancelled = { indexCancelled })
                } catch (e: Exception) {
                    Log.e(TAG_METRICS, "Line index failed", e)
                    null
                } ?: return@thread
            val ms = SystemClock.elapsedRealtime() - started
            Log.i(TAG_METRICS, "lineIndex ms=$ms lines=${index.newlineCount + 1} bytes=$size MBps=${size / 1e3 / maxOf(1, ms)}")
            runOnUiThread {
                if (this.source !== source) return@runOnUiThread
                original.index = index
                editor.indexStatus = "${index.newlineCount + 1} lines indexed in $ms ms"
                editor.onLineIndexReady()
                editor.logMemory("after line index")
            }
        }
    }

    /** Streams the pieces to a temporary file, then replaces the file with it, and reopens it. Undo history does not survive. */
    private fun save() {
        val tree = editor.document?.tree ?: return
        val path = openedPath
        val uri = openedUri
        status = "Saving…"
        thread(name = "save") {
            val started = SystemClock.elapsedRealtime()
            try {
                val temp = if (path != null) File("$path.rune-save") else File.createTempFile("save", ".tmp", cacheDir)
                temp.outputStream().buffered(1 shl 20).use { tree.writeTo(it) }
                if (path != null) {
                    Files.move(temp.toPath(), Paths.get(path), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } else if (uri != null) {
                    // The document is still reading the original, so nothing may read it while it is overwritten.
                    checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { out -> temp.inputStream().use { it.copyTo(out, 1 shl 20) } }
                    temp.delete()
                }
                val ms = SystemClock.elapsedRealtime() - started
                Log.i(TAG_METRICS, "save ms=$ms bytes=${tree.length}")
                runOnUiThread {
                    if (path != null) {
                        openPath(path)
                    } else if (uri != null) {
                        openUri(uri)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG_METRICS, "Save failed", e)
                runOnUiThread { status = "Save failed: $e" }
            }
        }
    }

    override fun onDestroy() {
        indexCancelled = true
        source?.close()
        super.onDestroy()
    }
}
