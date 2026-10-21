package com.rkeelan.rune

import androidx.compose.runtime.Stable
import androidx.compose.runtime.toMutableStateList
import java.io.Serializable

/**
 * A screen of the app. Each takes the whole window and replaces the one before it in a single frame, with no transition, and Back
 * returns to the one before. Screens are serializable, so the screens open survive the activity being recreated.
 */
sealed interface Screen : Serializable {
    /** Open documents above recent files, and Open and New. Always at the bottom of the stack. */
    data object Home : Screen

    /** The open document whose key ([com.rkeelan.rune.documents.DocumentFile.key]) is [key]. */
    data class Editor(val key: String) : Screen

    data object Settings : Screen
}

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

/** The screens open, with Home at the bottom and the one showing on top. Back closes the top one, and never closes a document. */
@Stable
class Navigation(screens: List<Screen> = listOf(Screen.Home)) {
    init {
        requireHomeAtBottom(screens)
    }

    private val screens = screens.toMutableStateList()

    val current: Screen get() = screens.last()

    val canGoBack: Boolean get() = screens.size > 1

    /** The screens, bottom first, to save with the activity. */
    val stack: List<Screen> get() = screens.toList()

    /** Opens [screen] over the one showing. */
    fun open(screen: Screen) {
        require(screen != Screen.Home) { "Home is always open, at the bottom" }
        screens += screen
    }

    /**
     * Opens [screen] over [from] if [from] is still on top. Taps open screens this way, because taps that queue behind a slow
     * frame are handled together, before the screen has been composed again, and would otherwise open a screen twice.
     */
    fun open(screen: Screen, from: Screen) {
        if (current == from) open(screen)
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
