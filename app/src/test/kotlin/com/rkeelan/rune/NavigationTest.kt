package com.rkeelan.rune

import com.rkeelan.rune.onedrive.FolderStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

/** The stack of screens over Home. */
class NavigationTest {
    private val navigation = Navigation()
    private val log = Screen.Editor("content://docs/Log.md")

    @Test
    fun `the app starts on Home alone, where Back leaves the app`() {
        assertEquals(Screen.Home, navigation.current)
        assertFalse(navigation.canGoBack)
        navigation.back()
        assertEquals(Screen.Home, navigation.current)
    }

    @Test
    fun `Back from the editor returns to Home`() {
        navigation.open(log)
        assertTrue(navigation.canGoBack)
        navigation.back()
        assertEquals(listOf(Screen.Home), navigation.stack)
    }

    @Test
    fun `a screen opens from another only while that one is on top`() {
        navigation.open(Screen.Settings, from = Screen.Home)
        navigation.open(Screen.Settings, from = Screen.Home)
        navigation.open(log, from = Screen.Home)
        assertEquals("a second tap finds Settings on top and opens nothing", listOf(Screen.Home, Screen.Settings), navigation.stack)
    }

    @Test
    fun `a screen closes itself only while it is on top`() {
        navigation.open(Screen.Settings)
        navigation.back(from = Screen.Settings)
        navigation.back(from = Screen.Settings)
        assertEquals(listOf(Screen.Home), navigation.stack)
    }

    @Test
    fun `a file opened from another app is shown over Home, whatever was open`() {
        navigation.open(Screen.Settings)
        navigation.reset(listOf(Screen.Home, log))
        assertEquals(listOf(Screen.Home, log), navigation.stack)
        navigation.back()
        assertEquals(Screen.Home, navigation.current)
    }

    @Test
    fun `Home is always at the bottom, alone`() {
        assertThrows(IllegalArgumentException::class.java) { navigation.open(Screen.Home) }
        assertThrows(IllegalArgumentException::class.java) { Navigation(listOf(log)) }
        assertThrows(IllegalArgumentException::class.java) { navigation.reset(listOf(Screen.Home, log, Screen.Home)) }
    }

    @Test
    fun `editors of documents no longer open are closed`() {
        val notes = Screen.Editor("/sdcard/notes.md")
        val restored = Navigation(listOf(Screen.Home, log, Screen.Settings, notes))
        restored.closeEditorsExcept { it == notes.key }
        assertEquals(listOf(Screen.Home, Screen.Settings, notes), restored.stack)
    }

    @Test
    fun `an activity recreated after the process was killed shows Home, and opens again the document whose editor was on top`() {
        val recreated = RecreatedScreens.of(listOf(Screen.Home, log)) { false }
        assertEquals(listOf(Screen.Home), recreated.screens)
        assertEquals(log.key, recreated.reopen)

        val settings = RecreatedScreens.of(listOf(Screen.Home, Screen.Settings)) { false }
        assertEquals(listOf(Screen.Home, Screen.Settings), settings.screens)
        assertEquals(null, settings.reopen)
    }

    @Test
    fun `an activity recreated in the same process shows the editor it had`() {
        val recreated = RecreatedScreens.of(listOf(Screen.Home, log)) { it == log.key }
        assertEquals(listOf(Screen.Home, log), recreated.screens)
        assertEquals(null, recreated.reopen)
    }

    @Test
    fun `the picker opens at a folder with the folders on the way to it behind it, in one step, over Home alone`() {
        val root = Screen.Folder(listOf(FolderStep.ROOT))
        val notes = Screen.Folder(listOf(FolderStep.ROOT, FolderStep("Notes", "d", "d!1")))
        navigation.open(listOf(Screen.Picker, root, notes), from = Screen.Home)
        navigation.open(listOf(Screen.Picker), from = Screen.Home)
        assertEquals("a second tap finds the picker on top and opens nothing", listOf(Screen.Home, Screen.Picker, root, notes), navigation.stack)
        assertTrue(notes.inPicker && Screen.Picker.inPicker && !Screen.Settings.inPicker)

        navigation.keepBottom(2)
        assertEquals(listOf(Screen.Home, Screen.Picker), navigation.stack)
        assertThrows(IllegalArgumentException::class.java) { navigation.keepBottom(0) }
    }

    @Test
    fun `a file opened in the picker shows as a tab of the one editor, over Home, in the picker's place`() {
        val root = Screen.Folder(listOf(FolderStep.ROOT))
        val plan = Screen.Editor("onedrive:d!2")
        navigation.open(listOf(Screen.Picker, root), from = Screen.Home)
        navigation.showOverPicker(log)
        assertEquals(listOf(Screen.Home, log), navigation.stack)

        navigation.open(listOf(Screen.Picker, root), from = log)
        navigation.showOverPicker(plan)
        assertEquals("the editor shows the new tab in place of the one the picker was shown over", listOf(Screen.Home, plan), navigation.stack)
        navigation.back()
        assertEquals(listOf(Screen.Home), navigation.stack)
        navigation.showEditor(log, from = Screen.Home)

        navigation.open(listOf(Screen.Picker, root), from = log)
        navigation.showOverPicker(log)
        assertEquals("the editor the picker was shown over is shown once", listOf(Screen.Home, log), navigation.stack)

        navigation.open(listOf(Screen.Picker, root), from = log)
        assertEquals(log, navigation.closePicker())
        assertEquals(listOf(Screen.Home, log), navigation.stack)
        assertEquals("with no picker open, nothing closes", log, navigation.closePicker())
    }

    @Test
    fun `closing the picker from a folder deep in it shows the editor it was shown over, in one step`() {
        val root = Screen.Folder(listOf(FolderStep.ROOT))
        val projects = Screen.Folder(listOf(FolderStep.ROOT, FolderStep("Projects", "d", "d!1")))
        val rune = Screen.Folder(projects.chain + FolderStep("Rune", "d", "d!2"))
        navigation.showEditor(log, from = Screen.Home)
        navigation.open(listOf(Screen.Picker, root, projects, rune), from = log)
        assertEquals(log, navigation.closePicker())
        assertEquals(listOf(Screen.Home, log), navigation.stack)
        assertEquals(log.key, navigation.lastEditor)
    }

    @Test
    fun `showing a tab replaces the editor shown, only if the screen it was asked from is still on top`() {
        val other = Screen.Editor("content://docs/Other.md")
        navigation.showEditor(log, from = Screen.Home)
        navigation.showEditor(other, from = log)
        assertEquals(listOf(Screen.Home, other), navigation.stack)
        navigation.showEditor(log, from = Screen.Home)
        assertEquals("asked from a screen no longer on top", listOf(Screen.Home, other), navigation.stack)
        navigation.open(Screen.Picker)
        navigation.showEditor(log)
        assertEquals("asked from no screen, it shows whatever is on top", listOf(Screen.Home, log), navigation.stack)
    }

    @Test
    fun `the editors of a document moved to another key show it under that key, and nothing else changes`() {
        val other = Screen.Editor("content://docs/Other.md")
        navigation.open(log)
        navigation.open(other)
        navigation.open(log)
        navigation.rekey(log.key, "onedrive:drive/new")
        assertEquals(listOf(Screen.Home, Screen.Editor("onedrive:drive/new"), other, Screen.Editor("onedrive:drive/new")), navigation.stack)
    }

    @Test
    fun `the screens survive being serialised, as the activity saves them`() {
        navigation.open(Screen.Picker)
        navigation.open(Screen.Folder(listOf(FolderStep.ROOT)))
        navigation.open(Screen.Folder(listOf(FolderStep.ROOT, FolderStep("Notes", "ABCDEF123456789", "0ABCDEF123456789!s01"))))
        navigation.open(log)
        val bytes = ByteArrayOutputStream().also { out -> ObjectOutputStream(out).use { it.writeObject(ArrayList(navigation.stack)) } }.toByteArray()
        val read = ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() }
        assertEquals(navigation.stack, read)
        assertEquals(Screen.Home, (read as List<*>)[0])
    }
}
