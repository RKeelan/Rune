package com.rkeelan.rune

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import com.rkeelan.rune.documents.DocumentFile
import com.rkeelan.rune.documents.OpenAt
import com.rkeelan.rune.documents.SafFile
import com.rkeelan.rune.editor.EditorView

class MainActivity : ComponentActivity() {
    private val app: RuneApplication get() = application as RuneApplication
    private lateinit var navigation: Navigation
    private lateinit var interactions: InteractionTimer
    private lateinit var closing: Closing

    /** The touch that started the file being opened, timed until its editor shows. */
    private var opening: PendingInteraction? = null

    private val pickFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { openPicked(it) } }

    private val createFile =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri -> uri?.let { openPicked(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val documents = app.documents

        @Suppress("UNCHECKED_CAST")
        val saved = savedInstanceState?.getSerializable(SCREENS, ArrayList::class.java) as List<Screen>?
        navigation = Navigation(saved ?: listOf(Screen.Home))
        closing = Closing(documents)
        interactions = InteractionTimer(FrameCommits.forWindow(window.decorView))
        val actions =
            ScreenActions(
                open = { pickFile.launch(arrayOf("text/*", "application/octet-stream")) },
                new = { createFile.launch("Untitled.md") },
                openRecent = { recent ->
                    opening = interactions.startPending("open-file")
                    open(DocumentFile.of(this, recent.key), OpenAt.Start, fromHome = true)
                },
                createEditor = { context ->
                    EditorView(context).apply {
                        id = R.id.editor
                        windowPolicy = app.windowPolicy
                        windowMoves = app.windowMoves
                        app.editor = this
                    }
                },
                editorReleased = { view -> if (app.editor === view) app.editor = null },
            )
        setContent {
            RuneTheme {
                // Test tags become resource ids in uiautomator dumps, which validation scripts read.
                Box(Modifier.semantics { testTagsAsResourceId = true }) {
                    CompositionLocalProvider(LocalInteractions provides interactions) {
                        RuneScreens(navigation, documents, closing, actions)
                    }
                }
            }
        }
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putSerializable(SCREENS, ArrayList(navigation.stack))
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean = interactions.dispatching(ev) { super.dispatchTouchEvent(ev) }

    /** Opens the file another app asked to show, or the dev flavour's launch extras name, with the editor over Home. */
    private fun handle(intent: Intent) {
        applyWindowTuning(intent, app)
        val uri = intent.data
        if ((intent.action == Intent.ACTION_VIEW || intent.action == Intent.ACTION_EDIT) && uri != null) {
            keepAccess(uri)
            open(SafFile(this, uri), OpenAt.Start, fromHome = false)
            return
        }
        val launch = launchFile(intent) ?: return
        open(DocumentFile.of(this, launch.key), launch.at, fromHome = false)
    }

    /** Opens a file from the system's pickers, keeping access to it so that it reopens from Home after a restart. */
    private fun openPicked(uri: Uri) {
        keepAccess(uri)
        open(SafFile(this, uri), OpenAt.Start, fromHome = true)
    }

    private fun keepAccess(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: SecurityException) {
            // A read-only grant, or one that cannot persist, such as most that "Open with" gives.
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                runeLog("access to $uri lasts only while the app runs")
            }
        }
    }

    /**
     * Opens [file] at [at], and shows its editor once its first page is in: over Home when opened from it, if Home is still on top,
     * or else as the only screen above Home, so that Back goes Home.
     */
    private fun open(file: DocumentFile, at: OpenAt, fromHome: Boolean) {
        app.documents.open(file, at) { document ->
            val editor = Screen.Editor(document.key)
            if (fromHome) {
                navigation.open(editor, from = Screen.Home)
            } else {
                navigation.reset(listOf(Screen.Home, editor))
            }
            opening?.shown()
            opening = null
        }
    }

    private companion object {
        const val SCREENS = "screens"
    }
}
