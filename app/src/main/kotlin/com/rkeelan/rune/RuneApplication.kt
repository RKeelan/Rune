package com.rkeelan.rune

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.core.ImeWindowPolicy
import com.rkeelan.rune.documents.DocumentHost
import com.rkeelan.rune.documents.Documents
import com.rkeelan.rune.documents.Recents
import com.rkeelan.rune.editor.EditorView
import com.rkeelan.rune.editor.WindowMoves
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Builds the app's objects by hand, and holds those that outlive an activity: the open documents above all. */
class RuneApplication : Application() {
    lateinit var documents: Documents
        private set

    /** The threads and storage the documents share. */
    lateinit var host: DocumentHost
        private set

    /** Where the keyboard's window goes and when it moves, which the dev flavour's launch extras can change. */
    var windowPolicy = ImeWindowPolicy()
    var windowMoves = WindowMoves()

    /** The editor view on screen, if any, for the debug receiver. */
    var editor: EditorView? = null

    /** Where open documents keep their journals and the private copies saving makes. */
    val privateDir: File get() = File(filesDir, "documents")

    override fun onCreate() {
        super.onCreate()
        // The dev flavour's SlowProvider runs in a process of its own, which must leave the documents' storage alone.
        if (getProcessName() != packageName) return
        val opened = AtomicInteger()
        val opens = Executors.newCachedThreadPool { Thread(it, "open-${opened.incrementAndGet()}").apply { isDaemon = true } }
        host = DocumentHost(Handler(Looper.getMainLooper()), privateDir, opens) { name -> singleThread("file-$name") }
        documents = Documents(host, Recents(File(filesDir, "recents.json"), singleThread("recents")))
        runeLog("application created (+${sinceProcessStart()} ms)")
    }

    private fun singleThread(name: String) = Executors.newSingleThreadExecutor { Thread(it, name).apply { isDaemon = true } }
}
