package org.example.danicnc

import com.github.micycle1.clipper2.Clipper
import com.github.micycle1.clipper2.core.FillRule
import com.github.micycle1.clipper2.core.PathD
import com.github.micycle1.clipper2.core.PathsD
import com.github.micycle1.clipper2.core.PointD
import com.github.micycle1.clipper2.offset.EndType
import com.github.micycle1.clipper2.offset.JoinType
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.tan

internal enum class PocketMode(private val label: String) {
    INSIDE("Inside Pocket"), BACKGROUND("Background Pocket");
    override fun toString() = label
}

internal enum class ContourTool(private val label: String) {
    FLAT("Flat End Mill"), V_BIT("V-Bit");
    override fun toString() = label
}

internal data class PocketBoundary(val x: Double, val y: Double, val width: Double, val height: Double)

internal object PocketContourExport {
    fun writeBoth(directory: Path, projectName: String, pocketProgram: String, contourProgram: String): Pair<Path, Path> {
        val first = directory.resolve("${projectName}_01_pocket.nc")
        val second = directory.resolve("${projectName}_02_contour.nc")
        require(!Files.exists(first) && !Files.exists(second)) { "A destination already exists. Choose another folder." }
        val stagedFirst = Files.createTempFile(directory, ".pocket-", ".tmp")
        try {
            val stagedSecond = Files.createTempFile(directory, ".contour-", ".tmp")
            try {
                Files.writeString(stagedFirst, pocketProgram, Charsets.US_ASCII)
                Files.writeString(stagedSecond, contourProgram, Charsets.US_ASCII)
                Files.move(stagedFirst, first)
                try {
                    Files.move(stagedSecond, second)
                } catch (e: IOException) {
                    try { Files.deleteIfExists(first) } catch (rollback: IOException) { e.addSuppressed(rollback) }
                    throw e
                }
            } finally {
                Files.deleteIfExists(stagedSecond)
            }
        } finally {
            Files.deleteIfExists(stagedFirst)
        }
        return first to second
    }
}

internal data class CombinedOperation(
    val paths: List<PreviewPath> = emptyList(),
    val warnings: List<String> = emptyList(),
    val residual: List<PreviewPath> = emptyList(),
    val boundary: PreviewPath? = null,
) {
    fun program(settings: CutSettings, safeZ: Double, label: String, diameterMm: Double = settings.bitMm): String =
        plan(settings, safeZ, label, diameterMm).render()

    /** Validates the export without building the G-code text; call [GCodeExporter.PlannedProgram.render] to export. */
    fun plan(settings: CutSettings, safeZ: Double, label: String,
             diameterMm: Double = settings.bitMm): GCodeExporter.PlannedProgram {
        require(paths.isNotEmpty()) { warnings.joinToString("\n").ifBlank { "No toolpaths to export." } }
        return GCodeExporter.planPaths(paths.map { it to settings }, safeZ, GCodeExporter.ExportTool(label, diameterMm))
    }
}

internal object CombinedToolpath {
    private const val PRECISION = ToolpathPreview.PRECISION
    private const val ARC = ToolpathPreview.ARC_TOLERANCE_MM
    /**
     * Densely flattened SVG curves make every inward offset quadratic in the vertex count, so the
     * machining area is simplified first. The tool keeps this much extra distance to stay clear.
     */
    private const val SIMPLIFY_MM = 0.002
    /** Residual stock thinner than twice this is offset rounding, not material left by the cutter. */
    private const val SLIVER_MM = 0.005

    fun pocket(contours: List<Contour>, settings: CutSettings, mode: PocketMode,
               boundary: PocketBoundary? = null, diameterMm: Double = settings.bitMm): CombinedOperation = calculate {
        require(contours.all { it.closed }) { "Pocket requires closed contours." }
        val outer = if (mode == PocketMode.BACKGROUND) rectangle(boundary) else null
        val shape = region(contours)
        val ids = contours.map { it.id }
        val exact = if (outer == null) shape else difference(PathsD().apply { add(outer) }, shape)
        require(exact.isNotEmpty()) { "The selected contours leave no area inside the machining boundary." }
        val area = Clipper.simplifyPaths(exact, SIMPLIFY_MM, true).filter { it.size >= 3 }.toCollection(PathsD())
        require(area.isNotEmpty()) { "The selected contours leave no area inside the machining boundary." }
        val radius = toolRadius(diameterMm)
        val step = diameterMm * settings.stepOverPercent / 100
        // Leave room for simplification, round-offset chord error and six-place G-code rounding.
        val firstDistance = radius + SIMPLIFY_MM + minOf(ARC, radius / 20) + 0.000002
        var distance = firstDistance
        val levels = mutableListOf<PathsD>()
        var pointCount = 0L
        repeat(10001) { level ->
            val next = offset(area, -distance)
            if (next.isEmpty()) return@calculate pocketResult(levels, area, radius, ids, outer)
            require(level < 10000) { "Pocket exceeds 10000 offset levels." }
            pointCount += next.sumOf { it.size.toLong() }
            require(pointCount <= 200000) { "Pocket exceeds 200000 points." }
            levels.add(next)
            distance += step
        }
        error("Unreachable offset limit")
    }

    fun contour(contours: List<Contour>, settings: CutSettings, tool: ContourTool,
                angle: Double, diameterMm: Double = settings.bitMm): CombinedOperation = calculate {
        require(contours.isNotEmpty()) { "Select SVG contours." }
        val maxRadius = toolRadius(diameterMm)
        val radius = if (tool == ContourTool.FLAT) maxRadius else {
            require(angle.isFinite() && angle in 1.0..179.0) { "V-bit angle must be between 1 and 179 degrees." }
            val engagement = settings.depthMm * tan(Math.toRadians(angle / 2))
            require(engagement <= maxRadius) { "Cut depth exceeds the cutting diameter of the V-bit." }
            engagement
        }
        val paths = when (settings.type) {
            CutType.ON_PATH -> contours.map { contour ->
                require(contour.points.all(::validCoordinate)) { "Invalid contour coordinates." }
                if (contour.closed) polygon(contour)
                PreviewPath(contour.points.copyOf(), contour.closed, listOf(contour.id))
            }
            CutType.INSIDE, CutType.OUTSIDE -> contours.flatMap { contour ->
                require(contour.closed) { "Inside and Outside require closed contours." }
                val shape = PathsD().apply { add(positive(polygon(contour))) }
                val delta = if (settings.type == CutType.INSIDE) -radius else radius
                val result = offset(shape, delta)
                require(result.size == 1) {
                    "Contour #${contour.id} disappears or splits at the selected tool size."
                }
                result.map { path(it, listOf(contour.id)) }
            }
            CutType.POCKET -> error("Choose On Path, Inside or Outside for Contour.")
        }
        CombinedOperation(paths)
    }

    private fun calculate(block: () -> CombinedOperation): CombinedOperation =
        try {
            block()
        } catch (e: RuntimeException) {
            CombinedOperation(warnings = listOf(e.message ?: "Invalid machining geometry."))
        }

    private fun pocketResult(levels: List<PathsD>, area: PathsD, radius: Double,
                             ids: List<Int>, outer: PathD?): CombinedOperation {
        val swept = PathsD()
        val paths = mutableListOf<PreviewPath>()
        var end: PointD? = null
        for (level in levels) {
            val pending = level.toMutableList()
            while (pending.isNotEmpty()) {
                val (index, start) = end?.let { closestEntry(pending, it) } ?: (0 to 0)
                val ring = pending.removeAt(index)
                paths += path(ring, ids, start)
                end = ring[start]
            }
            // The rings of one level are exactly the boundary of that level's region, so the disk swept
            // along all of them is the region grown by the radius minus the region shrunk by it.
            swept.addAll(difference(offset(level, radius), offset(level, -radius)))
        }
        // NonZero clipping treats the overlapping swept bands as their union.
        val remaining = difference(area, swept)
        // Drop slivers left by offset rounding; keep meaningful stock, including corner stock.
        val residual = offset(offset(remaining, -SLIVER_MM), SLIVER_MM).filter { abs(Clipper.area(it)) > 0.0001 }
        val warnings = buildList {
            if (paths.isEmpty()) add("The tool cannot fit in the pocket.")
            else if (offset(area, -radius).count { Clipper.area(it) > 0 } != area.count { Clipper.area(it) > 0 }) {
                add("A passage or region is too narrow for the selected tool.")
            }
            if (residual.isNotEmpty()) add("Residual stock is marked in orange. Check tight passages, corners and stepover.")
        }
        return CombinedOperation(paths, warnings, residual.map { path(it, ids) }, outer?.let { path(it, ids) })
    }

    /** Returns the index of the nearest ring and the index of its nearest vertex. */
    private fun closestEntry(rings: List<PathD>, from: PointD): Pair<Int, Int>? {
        var closest: Pair<Int, Int>? = null
        var bestDistance = Double.POSITIVE_INFINITY
        // Keep nearest-neighbour planning bounded for drawings with many disconnected regions.
        for (ringIndex in 0 until minOf(rings.size, 16)) {
            for ((index, point) in rings[ringIndex].withIndex()) {
                val dx = point.x - from.x
                val dy = point.y - from.y
                val distance = dx * dx + dy * dy
                if (distance < bestDistance) {
                    closest = ringIndex to index
                    bestDistance = distance
                }
            }
        }
        return closest
    }

    private fun region(contours: List<Contour>): PathsD {
        require(contours.isNotEmpty()) { "Select SVG contours." }
        val polygons = contours.map { contour ->
            PathsD().apply { add(positive(polygon(contour))) }
        }
        // Only full containment contributes nesting. Overlapping siblings are unioned.
        val areas = polygons.map { abs(Clipper.area(it[0])) }
        val bySize = polygons.indices.sortedByDescending { areas[it] }
        val children = mutableMapOf<Int?, MutableList<Int>>()
        for (index in bySize) {
            val bounds = contours[index].bounds
            val parent = bySize.asSequence().takeWhile { areas[it] > areas[index] }
                .filter { contours[it].bounds.contains(bounds) }
                .filter { difference(polygons[index], polygons[it]).isEmpty() }
                .minByOrNull { areas[it] }
            children.getOrPut(parent) { mutableListOf() }.add(index)
        }
        val filled = arrayOfNulls<PathsD>(polygons.size)
        fun collect(indices: List<Int>): PathsD {
            val rings = PathsD()
            for (index in indices) {
                rings.addAll(checkNotNull(filled[index]))
            }
            return Clipper.union(rings, null, FillRule.NonZero, PRECISION)
        }
        for (index in bySize.asReversed()) {
            val holes = children[index]
            filled[index] = if (holes == null) polygons[index] else difference(polygons[index], collect(holes))
        }
        val result = collect(children[null].orEmpty())
        require(result.isNotEmpty()) { "No valid closed machining area." }
        return result
    }

    private fun polygon(contour: Contour): PathD {
        require(contour.points.all(::validCoordinate)) { "Invalid coordinates in contour #${contour.id}." }
        val points = PathD()
        for (i in contour.points.indices step 2) {
            val point = PointD(contour.points[i], contour.points[i + 1])
            if (points.lastOrNull()?.let { samePoint(it, point) } != true) points.add(point)
        }
        while (points.size > 1 && samePoint(points.first(), points.last())) points.removeAt(points.lastIndex)
        val area = abs(Clipper.area(points))
        val simple = Clipper.union(PathsD().apply { add(points) }, null, FillRule.EvenOdd, PRECISION)
        require(points.size >= 3 && area > 1e-10 && simple.size == 1 && !selfIntersects(points) &&
            abs(abs(Clipper.area(simple[0])) - area) <= maxOf(0.00001, area * 0.000001)) {
            "Invalid or self-intersecting geometry in contour #${contour.id}."
        }
        return points
    }

    private data class Segment(val index: Int, val a: PointD, val b: PointD) {
        val minX = minOf(a.x, b.x)
        val maxX = maxOf(a.x, b.x)
        val minY = minOf(a.y, b.y)
        val maxY = maxOf(a.y, b.y)

        fun side(p: PointD) = (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x)

        fun intersects(other: Segment): Boolean {
            if (maxY < other.minY || other.maxY < minY) return false
            fun spansLine(a: Double, b: Double) = minOf(a, b) <= 0.0 && maxOf(a, b) >= 0.0
            return spansLine(side(other.a), side(other.b)) && spansLine(other.side(a), other.side(b))
        }
    }

    private fun selfIntersects(points: PathD): Boolean {
        val edges = points.indices.map { Segment(it, points[it], points[(it + 1) % points.size]) }
            .sortedBy { it.minX }
        for ((i, edge) in edges.withIndex()) {
            for (j in i + 1 until edges.size) {
                val other = edges[j]
                if (other.minX > edge.maxX) break
                val gap = abs(other.index - edge.index)
                if (gap != 1 && gap != points.lastIndex && edge.intersects(other)) return true
            }
        }
        return false
    }

    private fun positive(ring: PathD) =
        PathD().apply { addAll(if (Clipper.area(ring) < 0) ring.reversed() else ring) }

    private fun rectangle(boundary: PocketBoundary?): PathD {
        val (x, y, width, height) = requireNotNull(boundary) { "Set the outer machining boundary for Background Pocket." }
        require(width > 0 && height > 0 && listOf(x, y, x + width, y + height).all(::validCoordinate)) {
            "Outer machining boundary needs finite coordinates and positive width and height."
        }
        return PathD().apply {
            add(PointD(x, y))
            add(PointD(x + width, y))
            add(PointD(x + width, y + height))
            add(PointD(x, y + height))
        }
    }

    private fun offset(paths: PathsD, delta: Double): PathsD =
        Clipper.inflatePaths(paths, delta, JoinType.Round, EndType.Polygon, 2.0,
            minOf(ARC, abs(delta) / 20), PRECISION)

    private fun difference(subject: PathsD, clips: PathsD): PathsD =
        Clipper.difference(subject, clips, FillRule.NonZero, PRECISION)

    private fun path(ring: PathD, ids: List<Int>, start: Int = 0): PreviewPath {
        val xy = DoubleArray(ring.size * 2)
        for (i in ring.indices) {
            val point = ring[(i + start) % ring.size]
            xy[i * 2] = point.x
            xy[i * 2 + 1] = point.y
        }
        return PreviewPath(xy, true, ids)
    }

    private fun validCoordinate(value: Double) = value.isFinite() && abs(value) <= 1e8
    private fun samePoint(a: PointD, b: PointD) = hypot(a.x - b.x, a.y - b.y) < 0.0000005

    private fun toolRadius(diameterMm: Double): Double {
        require(diameterMm.isFinite() && diameterMm in 0.001..1000.0) {
            "Tool diameter must be between 0.001 and 1000 mm."
        }
        return diameterMm / 2
    }
}
