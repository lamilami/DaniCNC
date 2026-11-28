package org.example.danicnc

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.prefs.Preferences

class RecentFilesTest {
    private val node = Preferences.userRoot().node("org/example/danicnc/test-recent-${System.nanoTime()}")
    private val recent = RecentFiles(node)

    @AfterEach fun cleanup() = node.removeNode()

    @Test fun `newest first, no duplicates, limited to MAX`(@TempDir dir: File) {
        val files = (1..12).map { File(dir, "p$it.dcnc") }
        files.forEach(recent::add)
        recent.add(files[3])
        assertEquals(RecentFiles.MAX, recent.files.size)
        assertEquals(files[3].absoluteFile, recent.files[0])
        assertEquals(files[11].absoluteFile, recent.files[1])
        assertEquals(1, recent.files.count { it == files[3].absoluteFile })
    }

    @Test fun `remembers last folder across instances`(@TempDir dir: File) {
        val sub = File(dir, "projects").apply { mkdirs() }
        recent.add(File(sub, "a.svg"))
        assertEquals(sub.absoluteFile, RecentFiles(node).lastDir)
        assertEquals(listOf(File(sub, "a.svg").absoluteFile), RecentFiles(node).files)
    }

    @Test fun `remove and clear`(@TempDir dir: File) {
        val a = File(dir, "a.dcnc"); val b = File(dir, "b.dcnc")
        recent.add(a); recent.add(b)
        recent.remove(a)
        assertEquals(listOf(b.absoluteFile), recent.files)
        recent.clear()
        assertTrue(recent.files.isEmpty())
    }

    @Test fun `missing last folder is ignored`(@TempDir dir: File) {
        recent.lastDir = File(dir, "gone")
        assertNull(recent.lastDir)
    }
}
