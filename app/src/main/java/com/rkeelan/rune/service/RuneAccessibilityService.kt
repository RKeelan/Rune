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

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            val source = event.source ?: return
            val currentText = event.text.firstOrNull()?.toString() ?: return

            // Avoid processing our own changes
            if (currentText == lastProcessedText) return

            processTextChange(source, currentText)
        }
    }

    private fun processTextChange(source: AccessibilityNodeInfo, currentText: String) {
        // Find if any abbreviation matches at the end of the text
        for (snippet in snippets) {
            if (currentText.endsWith(snippet.abbreviation)) {
                performExpansion(source, currentText, snippet)
                return
            }
        }
    }

    private fun performExpansion(
        source: AccessibilityNodeInfo,
        currentText: String,
        snippet: Snippet
    ) {
        isProcessing = true

        // Calculate the new text
        val abbreviationLength = snippet.abbreviation.length
        val textBeforeAbbreviation = currentText.dropLast(abbreviationLength)
        val newText = textBeforeAbbreviation + snippet.expansion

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

    companion object {
        var isServiceEnabled: Boolean = false
            private set

        fun updateServiceStatus(enabled: Boolean) {
            isServiceEnabled = enabled
        }
    }
}
