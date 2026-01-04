package com.rkeelan.rune.service

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.rkeelan.rune.data.Snippet
import com.rkeelan.rune.data.SnippetRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Accessibility service that monitors text changes and performs snippet expansion.
 *
 * KNOWN LIMITATIONS:
 * - Apps using custom text editors (like QuickEdit) that don't expose text through
 *   standard accessibility APIs will not work. These apps use custom View implementations
 *   that render text directly without using EditText or exposing text content to
 *   accessibility services.
 * - Standard apps using EditText (WhatsApp, Gmail, Messages, etc.) work correctly.
 */
class RuneAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(Dispatchers.Main + Job())
    private var snippets: List<Snippet> = emptyList()
    private var lastProcessedText: String = ""
    private var isProcessing: Boolean = false

    override fun onCreate() {
        super.onCreate()
        val repository = SnippetRepository.getInstance(applicationContext)

        serviceScope.launch {
            repository.loadSnippets()
        }

        serviceScope.launch {
            repository.snippets.collectLatest { snippetList ->
                snippets = snippetList
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.packageName == "com.rkeelan.rune") return
        if (isProcessing) return

        // Handle both text change events and window content changes
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                handlePotentialTextChange(event)
            }
        }
    }

    private fun handlePotentialTextChange(event: AccessibilityEvent) {
        // Try to get text from the event first
        val eventText = event.text.firstOrNull()?.toString()

        if (eventText != null && eventText.isNotEmpty()) {
            if (eventText != lastProcessedText) {
                event.source?.let { source ->
                    processTextChange(source, eventText)
                }
            }
            return
        }

        // Search through all windows to find the app's text field
        val allWindows = windows

        for (window in allWindows) {
            val windowRoot = window.root ?: continue
            val windowPackage = windowRoot.packageName?.toString() ?: "unknown"

            // Skip keyboard and system UI windows
            if (windowPackage == "com.google.android.inputmethod.latin" ||
                windowPackage == "com.android.systemui") {
                continue
            }

            val textNode = findTextNode(windowRoot)

            if (textNode != null) {
                val text = textNode.text?.toString()

                if (text != null && text.isNotEmpty() && text != lastProcessedText) {
                    processTextChange(textNode, text)
                    return
                }
            }
        }
    }

    private fun findTextNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // First try to find focused input
        val focusedNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focusedNode != null) {
            val text = focusedNode.text
            if (text != null && text.isNotEmpty()) {
                return focusedNode
            }
        }

        // If no focused node with text, search for any node with text
        return searchForTextNode(root)
    }

    private fun searchForTextNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // First, recursively search for editable nodes with text
        val editableNode = findEditableNodeWithText(node)
        if (editableNode != null) {
            return editableNode
        }

        // If no editable node found, return any focused node with text
        val focusedNode = findFocusedNodeWithText(node)
        if (focusedNode != null) {
            return focusedNode
        }

        // Last resort: return any node with text (but skip very short text like titles)
        return findAnyNodeWithText(node)
    }

    private fun findEditableNodeWithText(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val text = node.text

        if (node.isEditable && text != null && text.length > 2) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val result = findEditableNodeWithText(child)
                if (result != null) return result
            }
        }
        return null
    }

    private fun findFocusedNodeWithText(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val text = node.text
        if (node.isFocused && text != null && text.length > 2) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val result = findFocusedNodeWithText(child)
                if (result != null) return result
            }
        }
        return null
    }

    private fun findAnyNodeWithText(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val text = node.text
        // Skip short text that's likely titles/labels
        if (text != null && text.length > 10) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val result = findAnyNodeWithText(child)
                if (result != null) return result
            }
        }
        return null
    }

    private fun processTextChange(source: AccessibilityNodeInfo, currentText: String) {
        // Find if any abbreviation matches at the end of the text
        val matchingSnippet = TextExpansionMatcher.findMatchingSnippet(currentText, snippets)
        if (matchingSnippet != null) {
            performExpansion(source, currentText, matchingSnippet)
        }
    }

    private fun performExpansion(
        source: AccessibilityNodeInfo,
        currentText: String,
        snippet: Snippet
    ) {
        isProcessing = true

        // Calculate the new text
        val newText = TextExpansionMatcher.performExpansion(currentText, snippet)

        // Perform the replacement
        val arguments = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                newText
            )
        }

        lastProcessedText = newText
        source.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)

        // Set cursor position to end
        val selectionArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newText.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newText.length)
        }
        source.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectionArgs)

        isProcessing = false
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        super.onDestroy()
    }
}
