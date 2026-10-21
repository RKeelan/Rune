package com.rkeelan.rune

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A document provider that is slow to answer an open, a read, or a write, or never answers it, for trying Rune's Cancel on Home and
 * in the editor, and closing a document, without a provider that misbehaves for real. It runs in a process of its own, so that an
 * open reaches it through Binder as one reaching another app's provider does. Open one of its files with the debug receiver's
 * `open` command:
 *
 * ```
 * adb shell am broadcast -p com.rkeelan.rune.dev -a com.rkeelan.rune.dev.DEBUG --es cmd open --es uri content://com.rkeelan.rune.dev.slow/hang/Log.md
 * ```
 *
 * - `hang/<name>`: never answers, and ignores the cancellation signal, as a provider restarting after Android killed it for not
 *   responding can.
 * - `honour/<name>`: never answers until the open is cancelled, and then gives up.
 * - `wait/<seconds>/<name>`: answers after that many seconds with a short Markdown file, as a provider downloading a file does.
 * - `read-hang/<name>`: opens at once a Markdown file of about 300 KB, whose reads the provider answers itself, as one streaming a
 *   file from the cloud does, and never answers a read past the first 64 KB, as one that has stopped answering does. It answers
 *   reads one at a time, so once one is stuck, so is every read after it.
 *
 * Files under `save-hang/`, `save-honour/`, and `save-wait/<seconds>/` open for reading at once, and treat an open for writing, as
 * saving makes, as `hang/`, `honour/`, and `wait/` treat an open for reading. A file under `save-slow/<KB per second>/` is about
 * 2 MB, and takes what is written to it through a pipe drained at that rate, as a provider uploading what it is given does; it
 * keeps what arrived only if the pipe is closed without an error.
 */
class SlowProvider : ContentProvider() {
    /** The files being written through a pipe, by path, which asking for a file's size and last-modified time waits for. */
    private val draining = ConcurrentHashMap<String, CountDownLatch>()

    override fun onCreate() = true

    // A read is opened through this, which takes the cancellation signal as a DocumentsProvider's does.
    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?, signal: CancellationSignal?): AssetFileDescriptor =
        AssetFileDescriptor(open(uri, signal), 0, AssetFileDescriptor.UNKNOWN_LENGTH)

    override fun openFile(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        if ('w' in mode) openForWriting(uri, mode, signal) else open(uri, signal)

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = openFile(uri, mode, null)

    private fun open(uri: Uri, signal: CancellationSignal?): ParcelFileDescriptor {
        when (val how = uri.pathSegments.firstOrNull()) {
            "hang", "honour", "wait" -> stall(how, uri, signal)
            "save-hang", "save-honour", "save-wait", "save-slow" -> Unit
            "read-hang" -> return stuckAfterFirstPage(served(uri))
            else -> throw FileNotFoundException("No such file as $uri")
        }
        return ParcelFileDescriptor.open(served(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun openForWriting(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        when (val how = uri.pathSegments.firstOrNull()) {
            "save-hang", "save-honour", "save-wait" -> stall(how.removePrefix("save-"), uri, signal)

            "save-slow" -> {
                val rate = uri.pathSegments.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: throw FileNotFoundException("No rate in $uri")
                return drained(served(uri), rate)
            }

            else -> throw FileNotFoundException("$uri cannot be written")
        }
        return ParcelFileDescriptor.open(served(uri), ParcelFileDescriptor.parseMode(mode))
    }

    /** Waits as [how], `hang`, `honour`, or `wait`, says, and throws [OperationCanceledException] if it gives up. */
    private fun stall(how: String, uri: Uri, signal: CancellationSignal?) {
        when (how) {
            "hang" -> CountDownLatch(1).await()

            "honour" -> {
                val cancelled = CountDownLatch(1)
                signal?.setOnCancelListener { cancelled.countDown() }
                cancelled.await()
                throw OperationCanceledException()
            }

            "wait" -> {
                val seconds = uri.pathSegments.getOrNull(1)?.toLongOrNull() ?: throw FileNotFoundException("No wait in $uri")
                val cancelled = CountDownLatch(1)
                signal?.setOnCancelListener { cancelled.countDown() }
                if (cancelled.await(seconds, TimeUnit.SECONDS)) throw OperationCanceledException()
            }
        }
    }

    /**
     * A pipe whose far end is read into [file] at [kbPerSecond]. What arrives replaces the file only if the writer closes the pipe
     * without an error, as Rune does once it has written the whole file.
     */
    private fun drained(file: File, kbPerSecond: Int): ParcelFileDescriptor {
        val (source, sink) = ParcelFileDescriptor.createReliablePipe()
        val done = CountDownLatch(1)
        draining[file.path] = done
        thread(name = "slow-drain", isDaemon = true) {
            val partial = File(file.path + ".part")
            try {
                val input = FileInputStream(source.fileDescriptor)
                partial.outputStream().use { out ->
                    val chunk = ByteArray(1024)
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        out.write(chunk, 0, n)
                        Thread.sleep(1000L / kbPerSecond)
                    }
                }
                // Throws if the writer closed the pipe with an error.
                source.checkError()
                partial.renameTo(file)
            } catch (_: IOException) {
                partial.delete()
            } finally {
                source.close()
                draining.remove(file.path, done)
                done.countDown()
            }
        }
        return sink
    }

    /**
     * [file] through a descriptor whose reads this provider answers on a thread of its own, answering none that starts past the
     * first 64 KB.
     */
    private fun stuckAfterFirstPage(file: File): ParcelFileDescriptor {
        val answering = HandlerThread("slow-reads").apply { start() }
        val callback =
            object : ProxyFileDescriptorCallback() {
                override fun onGetSize() = file.length()

                override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                    if (offset >= FIRST_PAGE) CountDownLatch(1).await()
                    RandomAccessFile(file, "r").use {
                        it.seek(offset)
                        return maxOf(0, it.read(data, 0, size))
                    }
                }

                override fun onRelease() {
                    answering.quitSafely()
                }
            }
        return context!!.getSystemService(StorageManager::class.java)
            .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(answering.looper))
    }

    /** The file an open of [uri] answers with, written on first use. */
    private fun served(uri: Uri): File {
        val file = File(context!!.cacheDir, "slow-" + uri.pathSegments.joinToString("-"))
        if (!file.exists()) {
            // Large enough that saving it through save-slow's pipe takes a while, and that read-hang's has pages past the first.
            val lines =
                when (uri.pathSegments.firstOrNull()) {
                    "save-slow" -> 60_000
                    "read-hang" -> 10_000
                    else -> 1
                }
            file.bufferedWriter().use { out ->
                out.write("# ${uri.lastPathSegment}\n\n")
                repeat(lines) { out.write("Served by the slow provider.\n") }
            }
        }
        return file
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME)
        val file = served(uri)
        // A file's size and last-modified time are those of what was last written to it in full.
        draining[file.path]?.await()
        val values =
            columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> uri.lastPathSegment
                    DocumentsContract.Document.COLUMN_SIZE -> file.length()
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> file.lastModified()
                    else -> null
                }
            }
        return MatrixCursor(columns).apply { addRow(values) }
    }

    override fun getType(uri: Uri) = "text/markdown"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    private companion object {
        const val FIRST_PAGE = 64 * 1024L
    }
}
