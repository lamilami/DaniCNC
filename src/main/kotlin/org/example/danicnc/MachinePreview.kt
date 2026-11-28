package org.example.danicnc

import javafx.geometry.Insets
import javafx.geometry.Point2D
import javafx.geometry.Pos
import javafx.scene.Cursor
import javafx.scene.canvas.Canvas
import javafx.scene.control.Button
import javafx.scene.control.ContextMenu
import javafx.scene.control.Label
import javafx.scene.control.MenuItem
import javafx.scene.control.SeparatorMenuItem
import javafx.scene.control.ToggleButton
import javafx.scene.control.ToggleGroup
import javafx.scene.control.Tooltip
import javafx.scene.input.MouseButton
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.scene.layout.Region
import javafx.scene.layout.VBox
import javafx.scene.paint.Color
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/**
 * Top view in millimetres, in one of two modes:
 * - [ViewMode.MACHINE] — how the CNC 1830 really moves: the coordinate system is fixed to the machine,
 *   the spindle (plunger) travels only along Y on its rail at X 0, and an X move slides the platform
 *   with the workpiece and toolpath underneath it. At the min-X/min-Y end of travel the platform corner
 *   sits at 0,0.
 * - [ViewMode.WORK] — "pro" view in the work coordinate system: the drawing is fixed and the spindle
 *   moves over it in X and Y.
 */
internal class MachinePreview(
    private val canUseWorkPoint: () -> Boolean,
    private val moveSpindle: (Point2D) -> Unit,
    private val zeroWorkPoint: (Point2D) -> Unit,
    /** Store the spindle's current machine position as the platform corner. */
    private val platformCornerAtSpindle: () -> Unit = {},
    initialMode: ViewMode = ViewMode.MACHINE,
    private val onModeChanged: (ViewMode) -> Unit = {},
) : VBox(6.0) {
    enum class ViewMode { MACHINE, WORK }
    /** Platform travel area: size and the machine position of its min-X/min-Y corner. */
    data class Platform(val size: Point2D, val cornerMachine: Point2D)
    private data class View(val center: Point2D, val scale: Double)

    private val canvas = Canvas()
    private val plot = object : Region() {
        init { children.add(canvas) }
        override fun layoutChildren() {
            canvas.width = width
            canvas.height = height
            draw()
        }
    }
    private val message = Label("Open a G-code file to show its toolpath.").apply { isWrapText = true }
    private val position = Label().apply { isWrapText = true }
    private val cursorCoordinates = Label("Cursor X —   Y — mm").apply { id = "machinePreviewCursorCoordinates" }
    private val cursorHomeDistance = Label("Distance to HOME: — mm").apply { id = "machinePreviewHomeDistance" }
    private val origin = Point2D.ZERO
    private var moves = emptyList<SimMove>()
    private var pathMin = origin
    private var pathMax = origin
    /** Spindle position in work coordinates. */
    private var spindle: Point2D? = null
    private var home: Point2D? = null
    private var machineZero: Point2D? = null
    /** WCO (machine − work) from the last status report. */
    private var workOffset: Point2D? = null
    private var platform: Platform? = null
    private var programMessage = message.text
    private var manualView: View? = null
    private var dragPoint: Point2D? = null
    private var cursorPoint: Point2D? = null

    var mode: ViewMode = initialMode
        private set

    private val machineBtn = ToggleButton("Machine").apply {
        id = "machinePreviewModeMachine"
        tooltip = Tooltip("As the machine moves: the spindle travels only along Y, the platform with the workpiece slides along X.")
    }
    private val workBtn = ToggleButton("Coordinates (Pro)").apply {
        id = "machinePreviewModeWork"
        tooltip = Tooltip("Work coordinate system: the drawing stays fixed, the spindle moves in X and Y.")
    }

    init {
        id = "machinePreview"
        padding = Insets(10.0)
        val title = Label("2D preview · Top view (mm)").apply { style = "-fx-font-weight: bold;" }
        val group = ToggleGroup()
        machineBtn.toggleGroup = group; workBtn.toggleGroup = group
        (if (mode == ViewMode.MACHINE) machineBtn else workBtn).isSelected = true
        group.selectedToggleProperty().addListener { _, old, new ->
            if (new == null) { old?.isSelected = true; return@addListener } // keep one mode selected
            setMode(if (new === machineBtn) ViewMode.MACHINE else ViewMode.WORK)
        }
        val fit = Button("Fit").apply {
            id = "machinePreviewFit"
            tooltip = Tooltip("Show the entire toolpath, platform and HOME")
            setOnAction { fitView() }
        }
        val spacer = Region()
        HBox.setHgrow(spacer, Priority.ALWAYS)
        val header = HBox(8.0, title, spacer, machineBtn, workBtn, fit).apply { alignment = Pos.CENTER_LEFT }
        position.managedProperty().bind(position.visibleProperty())
        position.isVisible = false
        children.addAll(header, plot, cursorCoordinates, cursorHomeDistance, position, message)
        setVgrow(plot, Priority.ALWAYS)
        canvas.cursor = Cursor.OPEN_HAND
        canvas.setOnMouseEntered { event -> updateCursor(Point2D(event.x, event.y)) }
        canvas.setOnMouseMoved { event -> updateCursor(Point2D(event.x, event.y)) }
        canvas.setOnMouseExited { updateCursor(null) }
        val moveHere = MenuItem("Move spindle here")
        val zeroHere = MenuItem("Set work zero here")
        val cornerHere = MenuItem("Platform corner = current spindle position").apply {
            setOnAction { platformCornerAtSpindle() }
        }
        val contextMenu = ContextMenu(moveHere, zeroHere, SeparatorMenuItem(), cornerHere)
        canvas.setOnContextMenuRequested { event ->
            val target = workPointAt(Point2D(event.x, event.y)) ?: return@setOnContextMenuRequested
            val disabled = !canUseWorkPoint()
            moveHere.isDisable = disabled
            zeroHere.isDisable = disabled
            cornerHere.isDisable = disabled
            moveHere.setOnAction { moveSpindle(target) }
            zeroHere.setOnAction { zeroWorkPoint(target) }
            contextMenu.show(canvas, event.screenX, event.screenY)
            event.consume()
        }
        canvas.setOnScroll { event ->
            if (event.deltaY == 0.0 || canvas.width < 90 || canvas.height < 90) return@setOnScroll
            val fitted = fittedView(canvas.width, canvas.height)
            val current = manualView ?: fitted
            val scale = (current.scale * exp(event.deltaY * 0.0025))
                .coerceIn(fitted.scale / 16, fitted.scale * 256)
            val cursorOffset = Point2D(event.x - canvas.width / 2, canvas.height / 2 - event.y)
            val center = current.center.add(cursorOffset.multiply(1 / current.scale - 1 / scale))
            manualView = View(center, scale)
            cursorPoint = Point2D(event.x, event.y)
            draw()
            event.consume()
        }
        canvas.setOnMousePressed { event ->
            if (event.button != MouseButton.PRIMARY) return@setOnMousePressed
            dragPoint = Point2D(event.x, event.y)
            canvas.cursor = Cursor.CLOSED_HAND
            event.consume()
        }
        canvas.setOnMouseDragged { event ->
            val previous = dragPoint ?: return@setOnMouseDragged
            if (!event.isPrimaryButtonDown || canvas.width < 90 || canvas.height < 90) return@setOnMouseDragged
            val current = manualView ?: fittedView(canvas.width, canvas.height)
            val center = current.center.add((previous.x - event.x) / current.scale, (event.y - previous.y) / current.scale)
            manualView = current.copy(center = center)
            dragPoint = Point2D(event.x, event.y)
            cursorPoint = dragPoint
            draw()
            event.consume()
        }
        canvas.setOnMouseReleased { event ->
            if (event.button != MouseButton.PRIMARY) return@setOnMouseReleased
            dragPoint = null
            canvas.cursor = Cursor.OPEN_HAND
            event.consume()
        }
    }

    fun setMode(next: ViewMode) {
        if (next == mode) return
        mode = next
        (if (mode == ViewMode.MACHINE) machineBtn else workBtn).isSelected = true
        onModeChanged(mode)
        updateMessage()
        fitView()
    }

    fun showProgram(result: Result<GCodeSimulation>?) {
        moves = result?.getOrNull()?.moves.orEmpty().filter { it.from.x != it.to.x || it.from.y != it.to.y }
        val points = moves.asSequence().flatMap { sequenceOf(it.from, it.to) }
        pathMin = Point2D(points.minOfOrNull { it.x } ?: 0.0, points.minOfOrNull { it.y } ?: 0.0)
        pathMax = Point2D(points.maxOfOrNull { it.x } ?: 0.0, points.maxOfOrNull { it.y } ?: 0.0)
        programMessage = when {
            result == null -> "Open a G-code file to show its toolpath."
            result.isFailure -> "Preview unavailable: ${result.exceptionOrNull()?.message}"
            moves.isEmpty() -> "The program has no XY moves."
            else -> "Blue: feed moves · Dashed: rapid moves · Brown: platform travel area"
        }
        updateMessage()
        fitView()
    }

    fun showPlatform(next: Platform?) {
        if (next == platform) return
        platform = next
        updateMessage()
        manualView = null
        draw()
    }

    /** Platform rectangle in work coordinates (min corner, max corner), when the work offset is known. */
    internal fun platformInWork(): Pair<Point2D, Point2D>? {
        val p = platform ?: return null
        val offset = workOffset ?: return null
        val min = p.cornerMachine.subtract(offset)
        return min to min.add(p.size)
    }

    /** True when the toolpath (all XY points) lies inside the platform; null when unknown. */
    internal fun toolpathInsidePlatform(): Boolean? {
        val (min, max) = platformInWork() ?: return null
        if (moves.isEmpty()) return null
        val eps = 1e-6
        return pathMin.x >= min.x - eps && pathMin.y >= min.y - eps && pathMax.x <= max.x + eps && pathMax.y <= max.y + eps
    }

    /** The machine view needs the platform and a reported position; otherwise the work view is drawn. */
    internal val machineFrameActive: Boolean
        get() = mode == ViewMode.MACHINE && platform != null && spindle != null && workOffset != null

    /**
     * Shift from work coordinates to the drawn frame. In the machine view the spindle is fixed at X 0
     * (it moves only in Y), so the platform shifts by −work X; Y is measured from the platform corner.
     */
    internal fun viewShift(): Point2D {
        if (!machineFrameActive) return Point2D.ZERO
        return Point2D(-spindle!!.x, workOffset!!.y - platform!!.cornerMachine.y)
    }

    private fun updateMessage() {
        val inside = toolpathInsidePlatform()
        message.text = when {
            inside == false -> "⚠ The toolpath goes OUTSIDE the platform travel area — move the work zero.\n$programMessage"
            mode == ViewMode.MACHINE && !machineFrameActive ->
                "$programMessage\nMachine view needs a connection to GRBL — showing work coordinates until then."
            else -> programMessage
        }
        message.style = if (inside == false) "-fx-text-fill: #c62828; -fx-font-weight: bold;" else ""
    }

    private fun fitView() {
        manualView = null
        draw()
    }

    fun showPosition(status: GrblStatus?, homeMachine: Axes?) {
        val work = status?.work
        val offset = if (work != null && status.machine != null) status.machine - work else null
        val nextSpindle = work?.let { Point2D(it.x, it.y) }
        val nextHome = if (offset != null && homeMachine != null) homeMachine - offset else null
        val nextZero = offset?.let { Point2D(-it.x, -it.y) }
        val nextHomePoint = nextHome?.let { Point2D(it.x, it.y) }
        if (spindle == nextSpindle && home == nextHomePoint && machineZero == nextZero) return
        val wasMachineFrame = machineFrameActive
        workOffset = offset?.let { Point2D(it.x, it.y) }
        spindle = nextSpindle
        home = nextHomePoint
        machineZero = nextZero
        if (wasMachineFrame != machineFrameActive) manualView = null
        updateMessage()
        fun coordinates(label: String, point: Point2D) =
            "$label X ${MachineControlPane.fmt(point.x)}, Y ${MachineControlPane.fmt(point.y)}"
        position.text = listOfNotNull(spindle?.let { coordinates("Spindle", it) },
            (home ?: machineZero)?.let { coordinates(if (home != null) "HOME" else "Machine zero", it) }).joinToString("   ·   ")
        position.isVisible = position.text.isNotEmpty()
        draw()
    }

    private fun fittedView(width: Double, height: Double): View {
        val points = if (machineFrameActive) {
            // Fixed framing so the view does not jump while the platform slides: the platform can
            // be anywhere from fully left of the spindle rail to fully right of it.
            val size = platform!!.size
            listOf(Point2D(-size.x, 0.0), Point2D(size.x, size.y))
        } else {
            val bed = platformInWork()
            listOfNotNull(origin, pathMin, pathMax, home ?: machineZero, bed?.first, bed?.second)
        }
        val minX = points.minOf { it.x }; val maxX = points.maxOf { it.x }
        val minY = points.minOf { it.y }; val maxY = points.maxOf { it.y }
        val scale = minOf((width - 82) / (maxX - minX).coerceAtLeast(10.0),
            (height - 82) / (maxY - minY).coerceAtLeast(10.0))
        return View(Point2D((minX + maxX) / 2, (minY + maxY) / 2), scale)
    }

    private fun updateCursor(point: Point2D?) {
        cursorPoint = point
        refreshCursorReadout()
    }

    private fun refreshCursorReadout() {
        val work = cursorPoint?.let(::workPointAt)
        cursorCoordinates.text = work?.let {
            "Cursor X ${MachineControlPane.fmt(it.x)}   Y ${MachineControlPane.fmt(it.y)} mm (work)"
        } ?: "Cursor X —   Y — mm"
        val distance = if (work != null) home?.distance(work) else null
        cursorHomeDistance.text = "Distance to HOME: ${distance?.let(MachineControlPane::fmt) ?: "—"} mm"
    }

    /** Canvas pixel → work coordinates (what move/zero commands use), in either view mode. */
    private fun workPointAt(point: Point2D): Point2D? {
        val width = canvas.width
        val height = canvas.height
        if (width < 90 || height < 90 || point.x !in 0.0..width || point.y !in 0.0..height) return null
        val (center, scale) = manualView ?: fittedView(width, height)
        val frame = center.add((point.x - width / 2) / scale, (height / 2 - point.y) / scale)
        return frame.subtract(viewShift())
    }

    private fun draw() {
        refreshCursorReadout()
        val width = canvas.width
        val height = canvas.height
        if (width < 90 || height < 90) return
        val (center, scale) = manualView ?: fittedView(width, height)
        val machineView = machineFrameActive
        val shift = viewShift()
        // Frame coordinates (grid, axes, spindle rail).
        fun fx(v: Double) = width / 2 + (v - center.x) * scale
        fun fy(v: Double) = height / 2 - (v - center.y) * scale
        // Work coordinates (platform, toolpath, markers) — shifted onto the frame in the machine view.
        fun x(v: Double) = fx(v + shift.x)
        fun y(v: Double) = fy(v + shift.y)

        val g = canvas.graphicsContext2D
        g.fill = Color.web("#f6f8fa")
        g.fillRect(0.0, 0.0, width, height)
        // Platform travel area — drawn first so the grid, toolpath and markers stay on top.
        platformInWork()?.let { (min, max) ->
            g.fill = Color.web("#f3e7cf")
            g.fillRect(x(min.x), y(max.y), (max.x - min.x) * scale, (max.y - min.y) * scale)
        }
        val target = 48 / scale
        val decade = 10.0.pow(floor(log10(target)))
        val step = (listOf(1, 2, 5, 10).first { it * decade >= target }) * decade
        g.stroke = Color.web("#dce4ea")
        g.lineWidth = 1.0
        g.setLineDashes()
        val gridX = fx(0.0) % (step * scale)
        val gridY = fy(0.0) % (step * scale)
        for (i in 0..ceil(width / (step * scale)).toInt()) {
            val px = gridX + i * step * scale
            g.strokeLine(px, 0.0, px, height)
        }
        for (i in 0..ceil(height / (step * scale)).toInt()) {
            val py = gridY + i * step * scale
            g.strokeLine(0.0, py, width, py)
        }
        g.stroke = Color.web("#748694")
        g.fill = Color.web("#334b5a")
        val axisX = fx(0.0)
        val axisY = fy(0.0)
        if (axisY in 0.0..height) {
            g.strokeLine(0.0, axisY, width, axisY)
            g.fillText("+X", width - 22, maxOf(axisY - 5, 14.0))
        }
        if (axisX in 0.0..width) {
            g.strokeLine(axisX, 0.0, axisX, height)
            g.fillText("+Y", minOf(axisX + 5, width - 22), 14.0)
        }
        g.fillText("Grid ${MachineControlPane.fmt(step)} mm" +
            if (machineView) " · machine view (platform moves in X)" else " · work coordinates", 8.0, height - 8)

        platformInWork()?.let { (min, max) ->
            val left = x(min.x); val top = y(max.y)
            val w = (max.x - min.x) * scale; val h = (max.y - min.y) * scale
            g.stroke = Color.web("#9c6b2f"); g.lineWidth = 2.0; g.setLineDashes()
            g.strokeRect(left, top, w, h)
            g.lineWidth = 1.0
            g.fill = Color.web("#7a5222")
            val size = platform!!.size
            g.fillText("Platform ${MachineControlPane.fmt(size.x)} × ${MachineControlPane.fmt(size.y)} mm",
                left + 6, (top + 16).coerceIn(14.0, height - 20))
        }

        if (machineView) {
            // The spindle rail: the plunger travels only along Y, at frame X 0.
            val sizeY = platform!!.size.y
            g.stroke = Color.web("#5f6b75"); g.lineWidth = 6.0; g.setLineDashes()
            g.strokeLine(fx(0.0), fy(0.0), fx(0.0), fy(sizeY))
            g.lineWidth = 1.0
            g.fill = Color.web("#5f6b75")
            g.fillText("Spindle · Y", fx(0.0) + 8, fy(sizeY) + 4)
        }

        for (rapid in listOf(true, false)) {
            g.stroke = Color.web(if (rapid) "#8899a8" else "#176bb2")
            if (rapid) g.setLineDashes(4.0, 4.0) else g.setLineDashes()
            for (move in moves) if (move.rapid == rapid) {
                g.strokeLine(x(move.from.x), y(move.from.y), x(move.to.x), y(move.to.y))
            }
        }
        g.setLineDashes()
        fun marker(point: Point2D, label: String, color: String, radius: Double, labelY: Double) {
            val px = x(point.x); val py = y(point.y)
            if (px !in 0.0..width || py !in 0.0..height) return
            g.stroke = Color.web(color)
            g.strokeOval(px - radius, py - radius, radius * 2, radius * 2)
            g.fill = Color.web(color)
            g.fillText(label, minOf(px + 10, width - 76), py + labelY)
        }
        marker(origin, "Work 0,0", "#334b5a", 3.0, 16.0)
        (home ?: machineZero)?.let {
            marker(it, if (home != null) "HOME" else "Machine 0,0", "#8a328a", 7.0, -10.0)
        }
        spindle?.let {
            if (machineView) {
                // Filled marker on the rail so the plunger stands out.
                g.fill = Color.web("#b84c00")
                g.fillOval(x(it.x) - 7, y(it.y) - 7, 14.0, 14.0)
                g.fillText("Spindle", x(it.x) + 10, y(it.y) + 30)
            } else marker(it, "Spindle", "#b84c00", 5.0, 30.0)
        }
    }
}
