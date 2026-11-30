package org.example.danicnc

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class CombinedToolpathTest {
    private val pocket = CutSettings(type = CutType.POCKET, bitMm = 2.0)
    private val contour = CutSettings(type = CutType.ON_PATH, feedMmMin = 875.0)

    @Test
    fun `rectangle and circle produce inward rings and show corner stock`() {
        val rectangle = rect(1, 0.0, 0.0, 24.0, 16.0)
        val rectangular = CombinedToolpath.pocket(listOf(rectangle), pocket, PocketMode.INSIDE)
        assertTrue(rectangular.paths.size > 2, rectangular.warnings.toString())
        assertTrue(rectangular.residual.isNotEmpty())
        for ((x, y) in samples(rectangular)) {
            assertTrue(x in 1.0..23.0 && y in 1.0..15.0)
        }
        val circular = CombinedToolpath.pocket(listOf(circle(1, 0.0, 0.0, 12.0)), pocket, PocketMode.INSIDE)
        assertTrue(circular.paths.size > 2, circular.warnings.toString())
        assertTrue(samples(circular).all { (x, y) -> hypot(x, y) <= 11.0 })
    }

    @Test
    fun `one and multiple nested islands have full cutter clearance`() {
        val outer = rect(1, 0.0, 0.0, 40.0, 26.0)
        val islands = listOf(rect(2, 5.0, 5.0, 13.0, 15.0), rect(3, 21.0, 8.0, 31.0, 19.0))
        for (count in 1..2) {
            val selected = islands.take(count)
            val result = CombinedToolpath.pocket(listOf(outer) + selected, pocket, PocketMode.INSIDE)
            assertTrue(result.paths.isNotEmpty(), result.warnings.toString())
            assertTrue(samples(result).all { (x, y) ->
                selected.all { island ->
                    val r = island.bounds
                    hypot(x - x.coerceIn(r.minX, r.maxX), y - y.coerceIn(r.minY, r.maxY)) >= 0.99999
                }
            })
        }
    }

    @Test
    fun `overlapping outlines union and narrow connections leave stock`() {
        val lobeA = rect(1, 0.0, 0.0, 12.0, 12.0)
        val neck = rect(2, 11.0, 5.5, 21.0, 6.5)
        val lobeB = rect(3, 20.0, 0.0, 32.0, 12.0)
        val result = CombinedToolpath.pocket(listOf(lobeA, neck, lobeB), pocket, PocketMode.INSIDE)
        assertTrue(samples(result).any { it.first < 10.0 })
        assertTrue(samples(result).any { it.first > 22.0 })
        assertTrue(samples(result).none { it.first in 13.0..19.0 })
        assertTrue(result.residual.any { path -> path.points.indices.step(2).any { path.points[it] in 12.0..20.0 } })
        assertTrue(result.warnings.isNotEmpty())
    }

    @Test
    fun `SVG branch leaves remain islands in the background and import accuracy is configurable`(@TempDir dir: Path) {
        val svg = dir.resolve("branch.svg")
        val original = """
            <svg xmlns="http://www.w3.org/2000/svg" width="40mm" height="30mm" viewBox="0 0 40 30">
              <path d="M 9 23 L 29 7 L 30 8 L 10 24 Z"/>
              <path d="M 17 17 Q 7 17 8 8 Q 18 9 17 17 Z"/>
              <path d="M 23 13 Q 29 13 33 18 Q 25 22 23 13 Z"/>
            </svg>
        """.trimIndent()
        Files.writeString(svg, original)
        val drawing = SvgLoader.load(svg.toFile(), 0.1)
        val coarse = SvgLoader.load(svg.toFile(), 0.7)
        assertTrue(drawing.contours.sumOf { it.pointCount } > coarse.contours.sumOf { it.pointCount })
        val before = drawing.contours.map { it.points.copyOf() }
        val background = CombinedToolpath.pocket(drawing.contours, pocket, PocketMode.BACKGROUND,
            PocketBoundary(0.0, 0.0, 40.0, 30.0))
        assertTrue(background.paths.isNotEmpty(), background.warnings.toString())
        assertNotNull(background.boundary)
        assertTrue(samples(background).all { (x, y) ->
            x in 1.0..39.0 && y in 1.0..29.0 &&
                drawing.contours.all { it.distanceTo(x, y) >= 0.99999 }
        })
        drawing.contours.zip(before).forEach { (c, coordinates) -> assertArrayEquals(coordinates, c.points) }
        assertEquals(original, Files.readString(svg))
    }

    @Test
    fun `V bit and pocket export standalone files with independent safe moves and feeds`(@TempDir dir: Path) {
        val shapes = listOf(rect(1, 0.0, 0.0, 14.0, 14.0), rect(2, 22.0, 2.0, 36.0, 16.0))
        val before = CombinedToolpath.contour(shapes, contour, ContourTool.V_BIT, 60.0)
        val pocketSettings = pocket.copy(depthMm = 2.0, passDepthMm = 0.75, spindleRpm = 10000)
        val clearing = CombinedToolpath.pocket(shapes, pocketSettings, PocketMode.INSIDE)
        val programA = clearing.program(pocketSettings, 7.0, "Pocket - Flat End Mill")
        val programB = CombinedToolpath.contour(shapes, contour, ContourTool.V_BIT, 60.0, 2.75)
            .program(contour, 9.0, "Contour - V-Bit", 2.75)
        assertEquals(before.program(contour, 9.0, "Contour - V-Bit", 2.75), programB)
        assertTrue(programB.contains("bit 2.75 mm"))
        val (fileA, fileB) = PocketContourExport.writeBoth(dir, "project", programA, programB)
        assertEquals("project_01_pocket.nc", fileA.fileName.toString())
        assertEquals("project_02_contour.nc", fileB.fileName.toString())
        assertEquals(programA, Files.readString(fileA))
        assertEquals(programB, Files.readString(fileB))
        Files.delete(fileA)
        assertThrows(IllegalArgumentException::class.java) {
            PocketContourExport.writeBoth(dir, "project", programA, programB)
        }
        assertFalse(Files.exists(fileA))
        assertEquals(programB, Files.readString(fileB))
        assertTrue(programA.contains("G1 Z-2 F200") && programA.contains("M3 S10000"))
        assertTrue(programB.contains(" F875") && programB.contains("G1 Z-1 F200") && programB.contains("M3 S12000"))
        for ((program, safe) in listOf(programA to 7, programB to 9)) {
            val lines = program.lines()
            assertTrue(lines.containsAll(listOf("G21", "G90", "G17", "G94", "G54")))
            val rapids = lines.indices.filter { lines[it].startsWith("G0 X") }
            assertTrue(rapids.size >= 2)
            assertTrue(rapids.all { lines[it - 1] == "G0 Z$safe" })
            assertTrue(program.endsWith("G0 Z$safe\nM5\nM2\n"))
            assertFalse(program.contains("M6"))
        }
        val inside = CombinedToolpath.contour(shapes, contour.copy(type = CutType.INSIDE), ContourTool.V_BIT, 90.0)
        val outside = CombinedToolpath.contour(shapes, contour.copy(type = CutType.OUTSIDE), ContourTool.V_BIT, 90.0)
        assertEquals(1.0, samples(inside).minOf { it.first }, 0.00001)
        assertEquals(-1.0, samples(outside).minOf { it.first }, 0.00001)
    }

    @Test
    fun `densely flattened curves pocket quickly without false residual stock`() {
        // 0.02 mm sampling of a 100 mm circle: about 15700 vertices; this took minutes before simplification.
        val count = 15708
        val dense = Contour(1, "dense circle", DoubleArray(count * 2) { index ->
            val angle = 2 * Math.PI * (index / 2) / count
            if (index % 2 == 0) 50 * cos(angle) else 50 * sin(angle)
        }, true)
        val settings = pocket.copy(bitMm = 6.0)
        val started = System.nanoTime()
        val result = CombinedToolpath.pocket(listOf(dense), settings, PocketMode.INSIDE)
        assertTrue((System.nanoTime() - started) / 1e9 < 10.0, "Pocket took too long")
        assertTrue(result.paths.isNotEmpty(), result.warnings.toString())
        assertTrue(result.residual.isEmpty(), "A circle pocket must not report residual stock")
        assertTrue(samples(result).all { (x, y) -> hypot(x, y) <= 47.0 })
        assertTrue(CombinedToolpath.pocket(listOf(rect(2, 0.0, 0.0, 24.0, 16.0)), pocket, PocketMode.INSIDE)
            .residual.size == 4, "A rectangle leaves stock in its four corners")
    }

    @Test
    fun `invalid shapes safety settings and missing boundary produce diagnostics`() {
        val open = Contour(1, "open", doubleArrayOf(0.0, 0.0, 8.0, 5.0), false)
        val bow = Contour(1, "bow", doubleArrayOf(0.0, 0.0, 10.0, 10.0, 10.0, 0.0, 0.0, 10.0), true)
        val narrow = rect(1, 0.0, 0.0, 20.0, 0.5)
        assertTrue(CombinedToolpath.pocket(listOf(open), pocket, PocketMode.INSIDE).warnings.single().contains("closed"))
        assertTrue(CombinedToolpath.pocket(listOf(bow), pocket, PocketMode.INSIDE).warnings.single().contains("self-intersecting"))
        assertTrue(CombinedToolpath.pocket(listOf(narrow), pocket, PocketMode.INSIDE).residual.isNotEmpty())
        assertTrue(CombinedToolpath.pocket(listOf(narrow), pocket, PocketMode.BACKGROUND).warnings.single().contains("boundary"))
        assertTrue(CombinedToolpath.contour(listOf(open), contour.copy(depthMm = 10.0), ContourTool.V_BIT, 90.0)
            .warnings.single().contains("diameter"))
        val result = CombinedToolpath.contour(listOf(open), contour, ContourTool.FLAT, 60.0)
        assertThrows(IllegalArgumentException::class.java) { result.program(contour, 0.0, "Contour") }
    }

    private fun rect(id: Int, left: Double, bottom: Double, right: Double, top: Double) =
        Contour(id, "rect $id", doubleArrayOf(left, bottom, right, bottom, right, top, left, top, left, bottom), true)

    private fun circle(id: Int, x: Double, y: Double, radius: Double): Contour =
        Contour(id, "circle $id", DoubleArray(720) { index ->
            val angle = Math.toRadians((index / 2).toDouble())
            if (index % 2 == 0) x + radius * cos(angle) else y + radius * sin(angle)
        }, true)

    private fun samples(result: CombinedOperation): List<Pair<Double, Double>> = result.paths.flatMap { path ->
        (path.points.indices step 2).flatMap { i ->
            val j = (i + 2) % path.points.size
            (0..4).map { step ->
                val t = step / 4.0
                (path.points[i] * (1 - t) + path.points[j] * t) to
                    (path.points[i + 1] * (1 - t) + path.points[j + 1] * t)
            }
        }
    }
}
