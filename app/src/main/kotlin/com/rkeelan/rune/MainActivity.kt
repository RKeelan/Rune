package com.rkeelan.rune

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.core.net.toUri
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.documents.DocumentFile
import com.rkeelan.rune.documents.OpenAt
import com.rkeelan.rune.documents.SafFile
import com.rkeelan.rune.editor.EDITOR_TEXT_SP
import com.rkeelan.rune.editor.EditorView

/**
 * Animations take no time: Compose finishes each in the frame it starts, so that a menu, the switch's thumb, and a swiped row settling
 * are drawn in their final state at once. Flings keep their own scale, and move as in any Android list.
 */
private object NoMotion : MotionDurationScale {
    override val scaleFactor = 0f
}

class MainActivity : ComponentActivity() {
    private val app: RuneApplication get() = application as RuneApplication
    private lateinit var navigation: Navigation
    private lateinit var interactions: InteractionTimer
    private lateinit var picker: Picker

    /** Has [navigation] follow a document moved to another key. */
    private lateinit var followMoves: (String, String) -> Unit
    private lateinit var updates: AppUpdates

    /** The touch that started the file being opened, timed until its editor shows. */
    private var opening: PendingInteraction? = null

    private val pickFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { openPicked(it) } }

    private val pickFileIn = registerForActivityResult(OpenDocumentIn()) { uri -> uri?.let { openPicked(it) } }

    private val createFile =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri -> uri?.let { openPicked(it) } }

    private val createFileIn = registerForActivityResult(CreateDocumentIn()) { uri -> uri?.let { openPicked(it) } }

    private val saveAsFile = registerForActivityResult(CreateTyped()) { uri -> uri?.let { savePicked(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The status bar is over the cloth of every screen's top, so its icons are light in both themes.
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        val documents = app.documents
        // So that Home's first frame lists the documents an earlier process had open.
        documents.awaitRestored(RESTORED_WAIT_MILLIS)

        @Suppress("UNCHECKED_CAST")
        val saved = savedInstanceState?.getSerializable(SCREENS, ArrayList::class.java) as List<Screen>?
        // An editor saved under a key its document has since been moved from follows it to its new key.
        val followed = saved?.map { if (it is Screen.Editor) Screen.Editor(documents.currentKey(it.key)) else it }
        val recreated = followed?.let { RecreatedScreens.of(it) { key -> documents.find(key) != null } }
        val savingAs = savedInstanceState?.getSerializable(SAVING_AS, Picker.SavingAs::class.java)
        val phoneStart = savedInstanceState?.getSerializable(PHONE_START, Picker.PhoneStart::class.java)
        // As the activity saved it, or else as the documents know it: from this process, or from the record an earlier one left.
        val lastEditor = (savedInstanceState?.getString(LAST_EDITOR) ?: documents.shown)?.let(documents::currentKey)
        navigation = Navigation(recreated?.screens ?: listOf(Screen.Home), lastEditor)
        followMoves = navigation::rekey
        documents.onKeyMoved = followMoves
        val closing = app.closing
        val opener =
            Picker.FileOpener(documents) { item, chain ->
                app.oneDriveFile(ItemRef(item.driveId, item.itemId), item.name, Picker.pathOf(chain), chain.lastOrNull()?.ref, chain)
            }
        picker = Picker(navigation, opener) { app.oneDrive }
        picker.restore(savingAs, phoneStart)
        interactions = InteractionTimer(FrameCommits.forWindow(window.decorView))
        updates = if (fakesUpdate(intent)) AppUpdates.faked(this) else AppUpdates(this)
        val actions =
            ScreenActions(
                openOnPhone = { pickFile.launch(OPENABLE_TYPES) },
                openOnPhoneIn = { folder -> pickFileIn.launch(folder.toUri()) },
                new = { createFile.launch("Untitled.md") },
                newOnPhoneIn = { folder, name -> createFileIn.launch(folder.toUri() to name) },
                saveAsOnPhone = { name -> saveAsFile.launch(name) },
                reopen = { key ->
                    opening = interactions.startPending("open-file")
                    open(fileFor(key), OpenAt.Remembered, from = Screen.Home)
                },
                reopenTab = { key, from, failed ->
                    opening = interactions.startPending("open-file")
                    open(fileFor(key), OpenAt.Remembered, from, failed)
                },
                createEditor = { context ->
                    EditorView(context, app.editorFaces(EDITOR_TEXT_SP * context.resources.configuration.fontScale)).apply {
                        id = R.id.editor
                        windowPolicy = app.windowPolicy
                        labelFace = bundledLabelFace(context.assets)
                        app.editor = this
                    }
                },
                editorReleased = { view -> if (app.editor === view) app.editor = null },
                signIn = { app.oneDrive.signIn(this) },
                checkForUpdates = { updates.checkNow() },
            )
        setContent(parent = window.decorView.createLifecycleAwareWindowRecomposer(NoMotion, lifecycle)) {
            RuneTheme {
                // Test tags become resource ids in uiautomator dumps, which validation scripts read.
                Box(Modifier.semantics { testTagsAsResourceId = true }) {
                    CompositionLocalProvider(LocalInteractions provides interactions, LocalInstallUpdate provides updates.install) {
                        RuneScreens(navigation, documents, closing, picker, app.oneDrive, app.preferences, actions)
                    }
                }
            }
        }
        if (savedInstanceState == null) handle(intent)
        // The editor on top when Android killed the process comes back once its file has opened again, if Home is still on top.
        recreated?.reopen?.let { open(fileFor(it), OpenAt.Remembered, from = Screen.Home) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        // Each time Rune comes into view, so that Home offers a version Play has had since, and an interrupted update resumes.
        updates.check()
    }

    override fun onResume() {
        super.onResume()
        // A sign-in's redirect arrives in onNewIntent, before this. Returning here without one, as Back from the Custom Tab does,
        // ends the sign-in, so that no later redirect can answer it.
        app.oneDrive.abandonSignIn()
    }

    override fun onDestroy() {
        // A move that ends before the next activity starts is followed by the key it saves under ([Documents.currentKey]).
        if (app.documents.onKeyMoved === followMoves) app.documents.onKeyMoved = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putSerializable(SCREENS, ArrayList(navigation.stack))
        outState.putString(LAST_EDITOR, navigation.lastEditor)
        outState.putSerializable(SAVING_AS, picker.savingAs)
        outState.putSerializable(PHONE_START, picker.phoneStart)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean = interactions.dispatching(ev) { super.dispatchTouchEvent(ev) }

    /**
     * Ends the sign-in with its redirect, or opens the file another app asked to show, or the dev flavour's launch extras name,
     * with the editor over Home.
     */
    private fun handle(intent: Intent) {
        val uri = intent.data
        if (uri != null && app.oneDrive.isRedirect(uri)) {
            app.oneDrive.finishSignIn(uri)
            return
        }
        applyTuning(intent, app)
        if ((intent.action == Intent.ACTION_VIEW || intent.action == Intent.ACTION_EDIT) && uri != null) {
            keepAccess(uri)
            open(SafFile(applicationContext, uri), OpenAt.Remembered, from = null)
            return
        }
        val launch = launchFile(intent) ?: return
        open(DocumentFile.of(applicationContext, launch.key, app.documents.recents.files.firstOrNull { it.key == launch.key }), launch.at, from = null)
    }

    /**
     * The file [key] names, as the recent files remember it, or the text recovered from the kept journal whose key it is.
     */
    private fun fileFor(key: String): DocumentFile {
        val documents = app.documents
        return documents.recoveredFile(key) ?: DocumentFile.of(applicationContext, key, documents.identityOf(key))
    }

    /**
     * Opens a file from the system's pickers, keeping access to it so that it reopens from Home after a restart. The picker closes,
     * and the file opens as a tab of the editor; the screen the picker was shown over, Home or the editor, shows how long it takes.
     */
    private fun openPicked(uri: Uri) {
        keepAccess(uri)
        val from =
            if (navigation.current.inPicker) {
                picker.stop()
                navigation.closePicker()
            } else {
                // Started from Home's recent folder, without Rune's picker.
                navigation.current
            }
        open(SafFile(applicationContext, uri), OpenAt.Remembered, from)
    }

    /**
     * Saves the document the picker was saving as a new file as the file the system's create-document picker made, or, should the
     * picker have forgotten it, as when Android killed the process meanwhile, opens that file as New does.
     */
    private fun savePicked(uri: Uri) {
        keepAccess(uri)
        if (!picker.saveToFile(SafFile(applicationContext, uri))) openPicked(uri)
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
     * Opens [file] at [at], and once its first page is in shows it as a tab of the editor, the only screen above Home, so that Back
     * goes Home: if [from], the screen it was opened from, is still on top, or whatever is on top if [from] is null. Why it could not
     * be opened goes to [failed], if given, and otherwise Home says it.
     */
    private fun open(file: DocumentFile, at: OpenAt, from: Screen?, failed: ((String) -> Unit)? = null) {
        app.documents.open(file, at, onFailed = failed) { document ->
            val editor = Screen.Editor(document.key)
            // Another tab's text leaves the screen, as when a restored tab finishes opening.
            if (navigation.current is Screen.Editor && navigation.current != editor && (from == null || navigation.current == from)) {
                leaveText(window.decorView)
            }
            navigation.showEditor(editor, from)
            opening?.shown()
            opening = null
        }
    }

    companion object {
        private const val SCREENS = "screens"
        private const val LAST_EDITOR = "lastEditor"

        /** The types the system's picker offers to open. */
        val OPENABLE_TYPES = arrayOf("text/*", "application/octet-stream")
        private const val SAVING_AS = "savingAs"
        private const val PHONE_START = "phoneStart"

        /**
         * How long the activity waits as it starts for the journals earlier processes left to be found. Finding them starts as the
         * app does, and reads only the head of each journal, so it is usually done before the activity starts; should storage be
         * slow, Home lists them when they are found instead.
         */
        private const val RESTORED_WAIT_MILLIS = 20L
    }
}

/**
 * The system's picker, asked to start in the folder whose document URI it is given, as a recent folder on the phone, and This phone
 * for a file on the phone, ask. Android treats the folder as a hint, which its picker may pass over.
 */
private class OpenDocumentIn : ActivityResultContract<Uri, Uri?>() {
    private val open = ActivityResultContracts.OpenDocument()

    override fun createIntent(context: Context, input: Uri): Intent =
        open.createIntent(context, MainActivity.OPENABLE_TYPES).putExtra(DocumentsContract.EXTRA_INITIAL_URI, input)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = open.parseResult(resultCode, intent)
}

/**
 * The system's create-document picker, asked to start in the folder whose document URI it is given, offering the name given with
 * the type its extension has (see [SaveAs.mimeTypeOf]), as New file on this phone asks for a file on the phone. Android treats the
 * folder as a hint, as it does for [OpenDocumentIn].
 */
private class CreateDocumentIn : ActivityResultContract<Pair<Uri, String>, Uri?>() {
    private val create = ActivityResultContracts.CreateDocument("application/octet-stream")

    override fun createIntent(context: Context, input: Pair<Uri, String>): Intent = create
        .createIntent(context, input.second)
        .setType(SaveAs.mimeTypeOf(input.second))
        .putExtra(DocumentsContract.EXTRA_INITIAL_URI, input.first)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = create.parseResult(resultCode, intent)
}

/** The system's create-document picker, given the name to offer, with the type its extension has (see [SaveAs.mimeTypeOf]). */
private class CreateTyped : ActivityResultContracts.CreateDocument("application/octet-stream") {
    override fun createIntent(context: Context, input: String): Intent = super.createIntent(context, input).setType(SaveAs.mimeTypeOf(input))
}
