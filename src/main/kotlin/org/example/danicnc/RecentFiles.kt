package org.example.danicnc

import java.io.File
import java.util.prefs.Preferences

/**
 * Recently opened/saved projects and SVG files plus the last used folder,
 * kept in the user's preferences so they survive restarts.
 */
class RecentFiles(private val prefs: Preferences = Preferences.userRoot().node("$PREFS_ROOT/recent")) {

    /** Most recent first. */
    val files: List<File>
        get() = (0 until MAX).mapNotNull { i -> prefs.get("file$i", null)?.takeIf { it.isNotBlank() }?.let(::File) }

    /** Last folder used by an Open/Save dialog, if it still exists. */
    var lastDir: File?
        get() = prefs.get("lastDir", null)?.let(::File)?.takeIf { it.isDirectory }
        set(value) {
            runCatching {
                if (value == null) prefs.remove("lastDir") else prefs.put("lastDir", value.absolutePath)
                prefs.flush()
            }
        }

    /** Moves [file] to the top of the list and remembers its folder. */
    fun add(file: File) {
        val f = file.absoluteFile
        store(listOf(f) + files.filterNot { same(it, f) })
        f.parentFile?.let { lastDir = it }
    }

    fun remove(file: File) = store(files.filterNot { same(it, file.absoluteFile) })

    fun clear() = store(emptyList())

    private fun store(list: List<File>) {
        runCatching {
            for (i in 0 until MAX) {
                val f = list.getOrNull(i)
                if (f == null) prefs.remove("file$i") else prefs.put("file$i", f.path)
            }
            prefs.flush()
        }
    }

    private fun same(a: File, b: File) = a.path.equals(b.path, ignoreCase = File.separatorChar == '\\')

    companion object {
        const val MAX = 10
        /** Preferences root; tests point it elsewhere (-Ddanicnc.prefs=...) so they never touch the user's lists. */
        val PREFS_ROOT: String get() = System.getProperty("danicnc.prefs", "org/example/danicnc")
    }
}
