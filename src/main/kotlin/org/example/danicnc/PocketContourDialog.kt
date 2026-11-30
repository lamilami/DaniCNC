package org.example.danicnc

import javafx.application.Platform
import javafx.geometry.Insets
import javafx.scene.canvas.Canvas
import javafx.scene.control.Button
import javafx.scene.control.ButtonType
import javafx.scene.control.CheckBox
import javafx.scene.control.ComboBox
import javafx.scene.control.Dialog
import javafx.scene.control.Label
import javafx.scene.control.ScrollPane
import javafx.scene.control.TextField
import javafx.scene.layout.BorderPane
import javafx.scene.layout.GridPane
import javafx.scene.layout.HBox
import javafx.scene.layout.VBox
import javafx.scene.paint.Color
import javafx.scene.shape.FillRule
import javafx.stage.DirectoryChooser
import javafx.stage.FileChooser
import javafx.stage.Window
import java.util.concurrent.Executor
import java.util.concurrent.Executors

internal class PocketContourDialog(
    owner: Window,
    private val contours: List<Contour>,
    private val projectName: String,
    safeZ: Double,
) : Dialog<ButtonType>() {
    private val pocket = OperationFields("pocket", CutSettings(type = CutType.POCKET), safeZ)
    private val contour = OperationFields("contour", CutSettings(), safeZ)
    private val mode = choice(PocketMode.entries)
    private val tool = choice(ContourTool.entries)
    private val side = choice(listOf(CutType.ON_PATH, CutType.INSIDE, CutType.OUTSIDE))
    private val angle = field("60")
    private val stepover = field("40")
    private val boundary = GridPane().apply { hgap = 8.0; vgap = 4.0 }
    private val bounds = listOf("Min X", "Min Y", "Width", "Height").map { label ->
        field("").also { boundary.row("$label, mm", it) }
    }
    private val original = toggle("Original Geometry")
    private val showPocket = toggle("Pocket")
    private val showContour = toggle("Contour")
    private val showResidual = toggle("Residual stock")
    private val canvas = Canvas(570.0, 420.0).apply { id = "pocketContourPreview" }
    private val status = Label().apply { isWrapText = true; maxWidth = 570.0 }
    private val pocketExport = Button("Export Pocket").apply { id = "exportPocket" }
    private val contourExport = Button("Export Contour").apply { id = "exportContour" }
    private val bothExport = Button("Export Both").apply { id = "exportBoth" }
    private var pocketJob: Job? = null
    private var contourJob: Job? = null
    /** Bumped by every calculation and on close; a background result from an older run is discarded. */
    @Volatile private var generation = 0
    /** Bumped when the settings of one operation change, so a running calculation does not resurrect it. */
    private var pocketVersion = 0
    private var contourVersion = 0
    private var calculating = false
    private var exporting = false

    /** [program] is validated but rendered to G-code text only when exported. */
    private class Job(val preview: CombinedOperation, val program: GCodeExporter.PlannedProgram?)

    init {
        initOwner(owner)
        title = "Pocket + Contour"
        isResizable = true
        dialogPane.buttonTypes += ButtonType.CLOSE
        pocket.grid.row("Pocket mode", mode)
        pocket.grid.row("Tool", Label("Flat End Mill"))
        pocket.grid.row("Stepover, %", stepover)
        contour.grid.row("Tool", tool)
        contour.grid.row("V-bit angle, °", angle)
        contour.grid.row("Cut Side", side)
        val settings = ScrollPane(VBox(10.0, heading("Pocket"), pocket.grid, boundary, heading("Contour"), contour.grid)).apply {
            isFitToWidth = true
            prefViewportWidth = 300.0
            prefViewportHeight = 480.0
        }
        val update = Button("Update Preview").apply { id = "updatePocketContour"; setOnAction { calculate() } }
        val preview = VBox(8.0, HBox(10.0, original, showPocket, showContour, showResidual), canvas, status)
        val commands = HBox(8.0, update, pocketExport, contourExport, bothExport)
        dialogPane.content = BorderPane(preview, null, null, commands, settings).apply {
            padding = Insets(8.0)
            BorderPane.setMargin(preview, Insets(0.0, 0.0, 0.0, 12.0))
            BorderPane.setMargin(commands, Insets(10.0, 0.0, 0.0, 0.0))
        }

        (pocket.fields + stepover + bounds).forEach { input ->
            input.textProperty().addListener { _, _, _ -> invalidate(pocketChanged = true) }
        }
        (contour.fields + angle).forEach { input ->
            input.textProperty().addListener { _, _, _ -> invalidate(pocketChanged = false) }
        }
        mode.valueProperty().addListener { _, _, _ -> updateControls(); invalidate(pocketChanged = true) }
        tool.valueProperty().addListener { _, _, _ -> updateControls(); invalidate(pocketChanged = false) }
        side.valueProperty().addListener { _, _, _ -> invalidate(pocketChanged = false) }
        listOf(original, showPocket, showContour, showResidual).forEach { it.setOnAction { draw() } }
        pocketExport.setOnAction { exportOne(pocketJob?.program, "${projectName}_01_pocket.nc") }
        contourExport.setOnAction { exportOne(contourJob?.program, "${projectName}_02_contour.nc") }
        bothExport.setOnAction { exportBoth() }
        setOnHidden { generation++ }
        updateControls()
        calculate()
    }

    private fun updateControls() {
        boundary.isVisible = mode.value == PocketMode.BACKGROUND
        boundary.isManaged = boundary.isVisible
        angle.isDisable = tool.value != ContourTool.V_BIT
    }

    private fun invalidate(pocketChanged: Boolean) {
        val hadPreview = if (pocketChanged) pocketJob != null else contourJob != null
        if (pocketChanged) {
            pocketJob = null; pocketVersion++
        } else {
            contourJob = null; contourVersion++
        }
        status.text = "Update Preview to apply the changed settings."
        updateExports()
        // Only the first edit removes the stale toolpaths; further keystrokes leave the canvas unchanged.
        if (hadPreview) draw()
    }

    /** Reads the fields here on the FX thread, then computes both operations on [executor]. */
    private fun calculate() {
        val pocketTask = prepare {
            val settings = pocket.settings(CutType.POCKET, stepover.number("Stepover"))
            val outer = if (mode.value == PocketMode.BACKGROUND) {
                require(bounds.none { it.text.isBlank() }) { "Set the outer machining boundary for Background Pocket." }
                PocketBoundary(bounds[0].number("Min X"), bounds[1].number("Min Y"),
                    bounds[2].number("Width"), bounds[3].number("Height"))
            } else null
            val diameter = pocket.diameter()
            val pocketMode = mode.value
            val safe = runCatching { pocket.safeHeight() }
            Pair({ CombinedToolpath.pocket(contours, settings, pocketMode, outer, diameter) },
                { result -> result.plan(settings, safe.getOrThrow(), "Pocket - Flat End Mill", diameter) })
        }
        val contourTask = prepare {
            val settings = contour.settings(side.value)
            val diameter = contour.diameter()
            val contourTool = tool.value
            val vAngle = if (contourTool == ContourTool.V_BIT) angle.number("V-bit angle") else 60.0
            val safe = runCatching { contour.safeHeight() }
            Pair({ CombinedToolpath.contour(contours, settings, contourTool, vAngle, diameter) },
                { result -> result.plan(settings, safe.getOrThrow(), "Contour - $contourTool", diameter) })
        }
        val run = ++generation
        val pocketAt = pocketVersion
        val contourAt = contourVersion
        calculating = true
        status.text = "Calculating…"
        updateExports()
        executor.execute {
            // A newer Update Preview or closing the dialog makes a queued run pointless.
            if (run != generation) return@execute
            val outcome = runCatching { pocketTask() to contourTask() }
            onFx {
                if (run != generation) return@onFx
                calculating = false
                outcome.onSuccess { (pocketResult, contourResult) ->
                    if (pocketAt == pocketVersion) pocketJob = pocketResult
                    if (contourAt == contourVersion) contourJob = contourResult
                    status.text = listOf("Pocket" to pocketJob, "Contour" to contourJob).joinToString("\n") { (name, job) ->
                        val preview = job?.preview ?: return@joinToString "$name: Update Preview to apply the changed settings."
                        "$name: " + preview.warnings.ifEmpty { listOf("${preview.paths.size} toolpaths") }.joinToString(" ")
                    }
                }.onFailure { e ->
                    status.text = "Calculation failed: ${e.message ?: e.javaClass.simpleName}"
                }
                updateExports()
                draw()
            }
        }
    }

    /**
     * [read] runs now and parses the fields; it returns the geometry calculation and the export check,
     * which run later in the background. Invalid fields become a warning without any toolpaths.
     */
    private fun prepare(
        read: () -> Pair<() -> CombinedOperation, (CombinedOperation) -> GCodeExporter.PlannedProgram>,
    ): () -> Job {
        val (geometry, plan) = try {
            read()
        } catch (e: IllegalArgumentException) {
            val job = Job(CombinedOperation(warnings = listOf(e.message ?: "Invalid machining settings.")), null)
            return { job }
        }
        return {
            val result = geometry()
            if (result.paths.isEmpty()) Job(result, null) else try {
                Job(result, plan(result))
            } catch (e: IllegalArgumentException) {
                Job(result.copy(warnings = result.warnings + (e.message ?: "Invalid export settings.")), null)
            }
        }
    }

    private fun updateExports() {
        val busy = calculating || exporting
        pocketExport.isDisable = busy || pocketJob?.program == null
        contourExport.isDisable = busy || contourJob?.program == null
        bothExport.isDisable = busy || pocketJob?.program == null || contourJob?.program == null
    }

    private fun exportOne(program: GCodeExporter.PlannedProgram?, name: String) {
        if (program == null) return
        val file = FileChooser().apply {
            title = "Export GRBL G-code"
            initialFileName = name
            extensionFilters += FileChooser.ExtensionFilter("G-code", "*.nc")
        }.showSaveDialog(dialogPane.scene.window) ?: return
        reportExport { GCodeExporter.writeProgram(file.toPath(), program.render()); "Exported ${file.name}" }
    }

    private fun exportBoth() {
        val first = pocketJob?.program ?: return
        val second = contourJob?.program ?: return
        val dir = DirectoryChooser().apply { title = "Choose G-code export folder" }
            .showDialog(dialogPane.scene.window)?.toPath() ?: return
        reportExport {
            val (a, b) = PocketContourExport.writeBoth(dir, projectName, first.render(), second.render())
            "Exported ${a.fileName} and ${b.fileName}"
        }
    }

    /** Renders and writes the G-code on [executor] so large programs do not freeze the dialog. */
    private fun reportExport(write: () -> String) {
        exporting = true
        status.text = "Exporting…"
        updateExports()
        executor.execute {
            val message = runCatching(write).getOrElse { e -> e.message ?: "G-code export failed." }
            onFx {
                exporting = false
                status.text = message
                updateExports()
            }
        }
    }

    private fun draw() {
        val geometry = contours.map { PreviewPath(it.points, it.closed, listOf(it.id)) }
        val pocket = pocketJob?.preview
        val outline = contourJob?.preview
        val all = geometry + listOfNotNull(pocket?.boundary) + pocket?.paths.orEmpty() + outline?.paths.orEmpty()
        val graphics = canvas.graphicsContext2D
        graphics.fill = Color.web("#f8fafc")
        graphics.fillRect(0.0, 0.0, canvas.width, canvas.height)
        // Plain loops: toolpaths can hold hundreds of thousands of vertices, so avoid boxing each one.
        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (path in all) {
            val points = path.points
            for (i in 0 until points.size - 1 step 2) {
                val x = points[i]
                val y = points[i + 1]
                if (!x.isFinite() || !y.isFinite()) continue
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (minX > maxX) return
        val scale = minOf((canvas.width - 32) / (maxX - minX).coerceAtLeast(0.01),
            (canvas.height - 32) / (maxY - minY).coerceAtLeast(0.01))
        fun trace(path: PreviewPath) {
            fun x(i: Int) = canvas.width / 2 + (path.points[i] - (minX + maxX) / 2) * scale
            fun y(i: Int) = canvas.height / 2 - (path.points[i + 1] - (minY + maxY) / 2) * scale
            if (path.points.size < 2 || path.points.any { !it.isFinite() }) return
            graphics.moveTo(x(0), y(0))
            for (i in 2 until path.points.size step 2) graphics.lineTo(x(i), y(i))
            if (path.closed) graphics.closePath()
        }
        fun stroke(paths: List<PreviewPath>, color: Color, vararg dashes: Double) {
            graphics.stroke = color
            graphics.lineWidth = 1.5
            graphics.setLineDashes(*dashes)
            graphics.beginPath()
            paths.forEach(::trace)
            graphics.stroke()
        }
        if (showResidual.isSelected) {
            graphics.fill = Color.web("#f59e0b", 0.47)
            graphics.fillRule = FillRule.EVEN_ODD
            graphics.beginPath()
            pocket?.residual.orEmpty().forEach(::trace)
            graphics.fill()
        }
        if (original.isSelected) stroke(geometry, Color.web("#475569"))
        if (showPocket.isSelected) {
            stroke(listOfNotNull(pocket?.boundary), Color.web("#64748b"), 2.0, 4.0)
            stroke(pocket?.paths.orEmpty(), Color.web("#2563eb"))
        }
        if (showContour.isSelected) stroke(outline?.paths.orEmpty(), Color.web("#db2777"), 6.0, 4.0)
    }

    private class OperationFields(prefix: String, defaults: CutSettings, safeZ: Double) {
        val grid = GridPane().apply { hgap = 8.0; vgap = 4.0 }
        private val bit = field(defaults.bitMm.toString())
        private val depth = field(defaults.depthMm.toString())
        private val pass = field(defaults.passDepthMm.toString())
        private val feed = field(defaults.feedMmMin.toString())
        private val plunge = field(defaults.plungeMmMin.toString())
        private val rpm = field(defaults.spindleRpm.toString())
        private val safe = field(safeZ.toString()).apply { id = "${prefix}SafeZ" }
        val fields = listOf(bit, depth, pass, feed, plunge, rpm, safe)

        init {
            listOf("Tool diameter, mm", "Cut depth, mm", "Depth per pass, mm", "Feed rate, mm/min",
                "Plunge rate, mm/min", "Spindle speed, RPM", "Safe Z, mm").zip(fields).forEach { (label, field) ->
                grid.row(label, field)
            }
        }

        fun settings(type: CutType, stepover: Double = 40.0) = CutSettings(
            type = type, depthMm = depth.number("Cut depth"),
            passDepthMm = pass.number("Depth per pass"), feedMmMin = feed.number("Feed rate"),
            plungeMmMin = plunge.number("Plunge rate"), stepOverPercent = stepover,
            spindleRpm = requireNotNull(rpm.text.trim().toIntOrNull()) { "Spindle speed must be a whole number." },
        )

        fun safeHeight() = safe.number("Safe Z").also(GCodeExporter::validateSafeZ)
        fun diameter() = bit.number("Tool diameter")
    }

    companion object {
        /** Runs geometry and export work off the FX thread. Tests may replace it with a direct executor. */
        internal var executor: Executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "pocket-contour").apply { isDaemon = true }
        }

        private fun onFx(action: () -> Unit) {
            if (Platform.isFxApplicationThread()) action() else Platform.runLater(action)
        }

        private fun heading(text: String) = Label(text).apply { style = "-fx-font-weight: bold;" }
        private fun field(value: String) = TextField(value).apply { prefColumnCount = 7 }
        private fun TextField.number(label: String): Double =
            requireNotNull(text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }) {
                "$label must be a finite number."
            }
        private fun toggle(text: String) = CheckBox(text).apply { isSelected = true }
        private fun <T> choice(values: List<T>) = ComboBox<T>().apply {
            items.setAll(values)
            selectionModel.selectFirst()
        }
        private fun GridPane.row(label: String, control: javafx.scene.Node) = addRow(rowCount, Label(label), control)
    }
}
