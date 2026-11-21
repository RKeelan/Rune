package com.rkeelan.rune

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import com.rkeelan.rune.onedrive.FolderStep
import java.io.Serializable

/**
 * A screen of the app. Each takes the whole window and replaces the one before it in a single frame, with no transition, and Back
 * returns to the one before. Screens are serializable, so the screens open survive the activity being recreated.
 */
sealed interface Screen : Serializable {
    /** Open documents above recent files and folders, and Open and New. Always at the bottom of the stack. */
    data object Home : Screen

    /**
     * The editor, showing the tab of the open document whose key ([com.rkeelan.rune.documents.DocumentFile.key]) is [key]. The stack
     * holds at most one, just above Home, so that Back from it always goes Home.
     */
    data class Editor(val key: String) : Screen

    data object Settings : Screen

    /** The snippets, which Settings opens. */
    data object Snippets : Screen

    /** The edit screen of the snippet [index] in the list of snippets, or of a new one if [index] is null. */
    data class Snippet(val index: Int?) : Screen

    /** The top level of Rune's file picker, which Open shows: OneDrive, and This phone, which hands off to the system's picker. */
    data object Picker : Screen

    /** A folder in OneDrive, the last of [chain], which is the way to it from the drive's root, the root first. */
    data class Folder(val chain: List<FolderStep>) : Screen {
        init {
            require(chain.isNotEmpty()) { "A folder is at least the root" }
        }

        val folder: FolderStep get() = chain.last()
    }
}

/** Whether this is one of the picker's screens. */
val Screen.inPicker: Boolean get() = this == Screen.Picker || this is Screen.Folder

/**
 * The screens an activity saved, as it is recreated: [screens] leaves out the editors of documents no longer open, as after Android
 * killed the process, so that Home shows rather than an empty editor, and [reopen] is the key of the document whose editor was on
 * top, if it is one of those, to open again.
 */
class RecreatedScreens(val screens: List<Screen>, val reopen: String?) {
    companion object {
        fun of(saved: List<Screen>, isOpen: (String) -> Boolean): RecreatedScreens {
            val top = (saved.lastOrNull() as? Screen.Editor)?.key
            return RecreatedScreens(saved.filter { it !is Screen.Editor || isOpen(it.key) }, top?.takeUnless(isOpen))
        }
    }
}

/**
 * The screens open, with Home at the bottom and the one showing on top. Back closes the top one, and never closes a document. It
 * remembers the key of the document the editor last showed, [lastEditor], from [lastEditor] given, as the activity saves it, or from
 * [screens].
 */
@Stable
class Navigation(screens: List<Screen> = listOf(Screen.Home), lastEditor: String? = null) {
    init {
        requireHomeAtBottom(screens)
    }

    private val screens = screens.toMutableStateList()

    /** The key of the document the editor showed last, which Home's Tabs shows again, if it has shown one. */
    var lastEditor: String? by mutableStateOf(screens.filterIsInstance<Screen.Editor>().lastOrNull()?.key ?: lastEditor)
        private set

    /** Notes the editor in [shown], if one is, as the one shown last. */
    private fun noted(shown: Collection<Screen>) {
        shown.filterIsInstance<Screen.Editor>().lastOrNull()?.let { lastEditor = it.key }
    }

    val current: Screen get() = screens.last()

    val canGoBack: Boolean get() = screens.size > 1

    /** The screens, bottom first, to save with the activity. */
    val stack: List<Screen> get() = screens.toList()

    /** Opens [screen] over the one showing. */
    fun open(screen: Screen) {
        require(screen != Screen.Home) { "Home is always open, at the bottom" }
        screens += screen
        noted(listOf(screen))
    }

    /**
     * Opens [screen] over [from] if [from] is still on top. Taps open screens this way, because taps that queue behind a slow
     * frame are handled together, before the screen has been composed again, and would otherwise open a screen twice.
     */
    fun open(screen: Screen, from: Screen) {
        if (current == from) open(screen)
    }

    /** Opens [opened] over [from], the first lowest, in a single frame, if [from] is still on top. */
    fun open(opened: List<Screen>, from: Screen) {
        if (current != from) return
        require(Screen.Home !in opened) { "Home is always open, at the bottom" }
        screens.addAll(opened)
        noted(opened)
    }

    /** Closes the screen showing, unless it is Home, where Back leaves the app instead. */
    fun back() {
        if (canGoBack) screens.removeAt(screens.lastIndex)
    }

    /** Closes [from] if it is still on top, so that two taps on its back arrow close it alone. */
    fun back(from: Screen) {
        if (current == from) back()
    }

    /** Replaces every screen with [stack], as a file opened from another app does: Home with the editor above it. */
    fun reset(stack: List<Screen>) {
        requireHomeAtBottom(stack)
        screens.clear()
        screens.addAll(stack)
        noted(stack)
    }

    /** Closes every screen above the lowest [count], in a single frame. */
    fun keepBottom(count: Int) {
        require(count >= 1) { "Home is always open" }
        while (screens.size > count) screens.removeAt(screens.lastIndex)
    }

    /**
     * Closes the picker's screens, if it is open, in a single frame, and returns the screen then on top: the one the picker was shown
     * over, Home or an editor.
     */
    fun closePicker(): Screen {
        val picker = screens.indexOf(Screen.Picker)
        if (picker > 0) keepBottom(picker)
        return current
    }

    /**
     * Shows [editor], the editor on the tab of the document it names, as the only screen above Home, in a single frame, in place of
     * any editor and of the picker, so that Back goes Home: if [from] is still on top, or whatever is on top if [from] is null.
     */
    fun showEditor(editor: Screen.Editor, from: Screen? = null) {
        if (from != null && current != from) return
        if (stack != listOf(Screen.Home, editor)) reset(listOf(Screen.Home, editor))
    }

    /** Closes the picker's screens and shows [editor] in their place, and in place of the editor the picker was shown over, if any. */
    fun showOverPicker(editor: Screen.Editor) = showEditor(editor)

    /** Has each editor of the document whose key was [from] show it under [to], the key it has been moved to. */
    fun rekey(from: String, to: String) {
        for (i in screens.indices) if (screens[i] == Screen.Editor(from)) screens[i] = Screen.Editor(to)
        if (lastEditor == from) lastEditor = to
    }

    /** Closes the editors of documents that are no longer open, as after the process has been restarted. */
    fun closeEditorsExcept(open: (String) -> Boolean) {
        screens.removeAll { it is Screen.Editor && !open(it.key) }
    }

    private companion object {
        fun requireHomeAtBottom(screens: List<Screen>) =
            require(screens.firstOrNull() == Screen.Home && Screen.Home !in screens.drop(1)) { "Home must be at the bottom alone: $screens" }
    }
}
