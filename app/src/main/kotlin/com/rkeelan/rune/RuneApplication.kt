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

/** Builds the app's objects by hand, and holds those that outlive an activity: the open documents above all. */
class RuneApplication : Application() {
    lateinit var documents: Documents
        private set

    /** Where the keyboard's window goes and when it moves, which the dev flavour's launch extras can change. */
    var windowPolicy = ImeWindowPolicy()
    var windowMoves = WindowMoves()

    /** The editor view on screen, if any, for the debug receiver. */
    var editor: EditorView? = null

    override fun onCreate() {
        super.onCreate()
        val io = Executors.newSingleThreadExecutor { Thread(it, "io").apply { isDaemon = true } }
        val privateDir = File(filesDir, "documents")
        // Private copies made by saving in an earlier process, whose documents are no longer open. Queued first, so that it
        // runs before any save in this process makes a copy.
        io.execute { privateDir.deleteRecursively() }
        val host = DocumentHost(Handler(Looper.getMainLooper()), io, privateDir)
        documents = Documents(host, Recents(File(filesDir, "recents.json"), io))
        runeLog("application created (+${sinceProcessStart()} ms)")
    }
}
