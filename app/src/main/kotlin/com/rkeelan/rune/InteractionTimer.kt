package com.rkeelan.rune

import android.view.MotionEvent
import android.view.View
import androidx.compose.runtime.staticCompositionLocalOf

/** Runs actions once a frame has been committed: Android has submitted it for display. */
fun interface FrameCommits {
    /** Runs [action] on the main thread once the next frame drawn has been committed. */
    fun afterCommit(action: () -> Unit)

    companion object {
        /** Follows the frames of the window that [view] is in. */
        fun forWindow(view: View) = FrameCommits { action -> view.viewTreeObserver.registerFrameCommitCallback(action) }
    }
}

/** Times an interaction from the input that caused it to the commit of the frame that shows its result. */
interface Interactions {
    /**
     * Called from a touch's handler, such as a click, before the change it makes to what is shown. [name] is a word or two, such
     * as "undo". Only a touch in the activity's window, handled while it is dispatched, is timed; anything else is logged as untimed.
     */
    fun start(name: String)

    /**
     * Called from a touch's handler for a change whose result reaches the screen only later, such as opening a file, whose first
     * page is read on another thread. The time runs from the touch to the commit of the frame drawn after [PendingInteraction.shown].
     */
    fun startPending(name: String): PendingInteraction
}

/** An interaction whose result is not on screen yet. */
fun interface PendingInteraction {
    /** Called on the main thread as the result is put on screen, before the frame that draws it. */
    fun shown()
}

/** The screens' [Interactions]; untimed unless MainActivity provides its [InteractionTimer]. */
val LocalInteractions =
    staticCompositionLocalOf<Interactions> {
        object : Interactions {
            override fun start(name: String) = Unit

            override fun startPending(name: String) = PendingInteraction {}
        }
    }

/**
 * Times interactions from the touch event that caused them to the commit of the frame that shows their result, and logs each as
 * `RUNE interaction <name> <ms> ms`. MainActivity dispatches each touch through [dispatching], so [start] knows which touch it is
 * timing.
 */
class InteractionTimer(
    private val commits: FrameCommits,
    /** The time on input events' clock, in nanoseconds. */
    private val now: () -> Long = System::nanoTime,
    private val log: (String) -> Unit = ::runeLog,
) : Interactions {
    /** When the touch being dispatched happened, on [now]'s clock; 0 between touches. */
    private var touchNanos = 0L

    /** Dispatches [event] with [dispatch], so that an interaction started meanwhile is timed from it. */
    fun dispatching(event: MotionEvent, dispatch: () -> Boolean): Boolean {
        touchNanos = event.eventTimeNanos
        try {
            return dispatch()
        } finally {
            touchNanos = 0L
        }
    }

    override fun start(name: String) {
        val from = touchNanos
        if (from == 0L) {
            log("interaction $name untimed: not started by a touch being dispatched")
            return
        }
        timeFrom(name, from)
    }

    override fun startPending(name: String): PendingInteraction {
        val from = touchNanos.takeIf { it != 0L } ?: now()
        return PendingInteraction { timeFrom(name, from) }
    }

    private fun timeFrom(name: String, from: Long) {
        commits.afterCommit { log("interaction $name ${formatMillis(now() - from)}") }
    }
}
