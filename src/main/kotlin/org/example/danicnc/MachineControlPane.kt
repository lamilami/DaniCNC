package org.example.danicnc

import javafx.animation.KeyFrame
import javafx.animation.PauseTransition
import javafx.animation.Timeline
import javafx.application.Platform
import javafx.collections.FXCollections
import javafx.geometry.HPos
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.control.*
import javafx.scene.input.KeyCode
import javafx.scene.layout.*
import javafx.stage.FileChooser
import javafx.util.Duration
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * CNC 1830 machine control over a serial port (GRBL), modelled on grblControl/Candle:
 * connection and GRBL settings, live state with work/machine coordinates, homing,
 * zeroing, jogging, spindle, overrides, console and G-code streaming.
 *
 * @param projectProgram generates (name, G-code) from the open project, or null when cancelled.
 */
class MachineControlPane(
    private val projectProgram: (() -> Pair<String, String>?)? = null,
) : BorderPane() {

    private data class ConsoleLine(val text: String, val kind: GrblController.LogKind)

    private var settings = MachineSettings.load()
    private var port: SerialGrblPort? = null
    private var programSource = ""
    private val recentFiles = RecentFiles()
    /** Shared with the main window and persisted between sessions. */
    private var lastDir: File?
        get() = recentFiles.lastDir
        set(value) { recentFiles.lastDir = value }

    private val controller = GrblController { data ->
        val p = port ?: throw IOException("Not connected.")
        try { p.write(data) } catch (e: IOException) { Platform.runLater { connectionLost(e.message) } }
    }
    private val poll = Timeline().apply { cycleCount = Timeline.INDEFINITE }
    private val preview = MachinePreview(
        canUseWorkPoint = { port != null && controller.canUseWorkPoint },
        moveSpindle = { point ->
            runAction {
                check(port != null) { "Connect to GRBL to move the spindle." }
                controller.jogToWorkPoint(fmt(point.x), fmt(point.y), fmt(settings.jogFeed),
                    liftZ = settings.liftZ.takeIf { settings.liftBeforeXy })
            }
        },
        zeroWorkPoint = { point ->
            runAction {
                check(port != null) { "Connect to GRBL to set the work origin." }
                controller.zeroWorkPoint(point.x, point.y)
            }
        },
        platformCornerAtSpindle = { platformCornerAtSpindle() },
        initialMode = if (settings.previewMachineView) MachinePreview.ViewMode.MACHINE else MachinePreview.ViewMode.WORK,
        onModeChanged = { mode -> updateSettings { it.copy(previewMachineView = mode == MachinePreview.ViewMode.MACHINE) } },
    )

    // ---- Connection & settings
    private val portBox = ComboBox<String>().apply { id = "machinePort"; isEditable = true; prefWidth = 150.0 }
    private val refreshBtn = Button("⟳").apply { tooltip = Tooltip("Refresh serial ports") }
    private val baudBox = ComboBox(FXCollections.observableArrayList(MachineSettings.BAUD_RATES)).apply {
        id = "machineBaud"; isEditable = true; prefWidth = 110.0
        converter = object : javafx.util.StringConverter<Int>() {
            override fun toString(v: Int?) = v?.toString() ?: ""
            override fun fromString(s: String) = s.trim().toIntOrNull() ?: settings.baud
        }
    }
    private val connectBtn = Button("Connect").apply { id = "machineConnect"; maxWidth = Double.MAX_VALUE }
    private val connectionLabel = Label("Disconnected")
    private val settingsError = Label().apply { isWrapText = true; style = "-fx-text-fill: #b71c1c;" }
    private val settingFields = mutableListOf<() -> Unit>()

    // ---- State
    private val stateLabel = Label("—").apply {
        id = "machineState"; maxWidth = Double.MAX_VALUE; alignment = Pos.CENTER
        style = stateStyle("#90a4ae")
    }
    private val workDro = List(3) { droLabel() }
    private val machineDro = List(3) { droLabel(small = true) }
    private val feedLabel = Label("Feed: —")
    private val spindleLabel = Label("Spindle: —")
    private val bufferLabel = Label("Buffer: —")
    private val pinsLabel = Label("")

    // ---- Controls
    private val homeBtn = btn("Home", "") { home() }.apply {
        id = "machineHome"
        settingFields += {
            text = if (settings.limitSwitches) "Home (\$H)" else "Home (X0 Y0)"
            tooltip = Tooltip(if (settings.limitSwitches)
                "\$H — homing cycle: Z rises to its limit switch first, then X and Y.\n" +
                    "Home BEFORE setting Zero XY / Zero Z — homing redefines machine coordinates."
            else "Return to work X0 Y0: raise Z to Safe Z +${fmt(settings.liftZ)} mm, travel to X0 Y0 and stay at Safe Z.\n" +
                "Use Zero test to go down to Z0. No limit switches are configured, so \$H is not used.")
        }
    }
    private val unlockBtn = btn("Unlock", "\$X — clear alarm lock") { controller.command("\$X") }
    private val resetBtn = btn("Reset", "Ctrl+X — soft reset") { controller.realtime(GrblProtocol.SOFT_RESET) }
        .apply { style = "-fx-text-fill: #b71c1c; -fx-font-weight: bold;" }
    private val zeroXyBtn = btn("Zero XY", "G10 L20 P0 X0 Y0 — current position becomes work X0 Y0") { controller.setWorkZero("X0Y0") }
    private val zeroZBtn = btn("Zero Z", "G10 L20 P0 Z0 — current position becomes work Z0") { controller.setWorkZero("Z0") }
    private val restoreBtn = btn("Restore origin", "Lift to Safe Z (G53), go to work X0 Y0, then down to Z0") { restoreOrigin() }
    private val safeBtn = btn("Safe position", "Lift to Safe Z in machine coordinates (G53)") { safePosition() }
    private val liftBtn = btn("Safe Z", "Move Z to Safe Z above work Z0 (the material top) and stop.\n" +
        "Only Z moves (G90 G0 Z…). Set Zero Z on the material first.") {
        controller.command("G21G90G0Z${fmt(settings.liftZ)}")
    }.apply { id = "machineLiftZ"; settingFields += { text = "Safe Z +${fmt(settings.liftZ)}" } }
    private val zeroTestBtn = btn("Zero test", "Go to work Z0 at the current X/Y to check the bit against the material top.\n" +
        "Rapid only down to Z+1, the last millimetre at $ZERO_TEST_FEED mm/min.\n" +
        "If the tip does not just touch the surface, the bit has moved in the collet — re-run Zero Z.") { zeroTest() }
        .apply { id = "machineZeroTest" }
    private val probeBtn = btn("Z-probe", "Touch-plate probing: Z moves down until the bit touches a metal plate\n" +
        "wired to the GRBL probe pin (G38.2). Needs a touch plate — without one the bit plunges into the material.") { probeZ() }
    private val checkBtn = ToggleButton("Check mode").apply {
        tooltip = Tooltip("\$C — GRBL checks G-code without moving.\nLeaving check mode resets GRBL.")
        maxWidth = Double.MAX_VALUE; setOnAction { controller.command("\$C") }
    }
    private val holdBtn = btn("Feed hold", "! — pause motion") { controller.realtime(GrblProtocol.FEED_HOLD) }
    private val cycleBtn = btn("Cycle start", "~ — resume motion") { controller.realtime(GrblProtocol.CYCLE_START) }

    private val jogStep = ComboBox(FXCollections.observableArrayList(0.01, 0.1, 1.0, 5.0, 10.0, 50.0, 100.0)).apply {
        id = "jogStep"; isEditable = true; prefWidth = 90.0
        converter = object : javafx.util.StringConverter<Double>() {
            override fun toString(v: Double?) = v?.let { fmt(it) } ?: ""
            override fun fromString(s: String) = s.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it > 0 } ?: settings.jogStep
        }
    }
    private val jogFeed = TextField().apply { id = "jogFeed"; prefColumnCount = 6 }
    private val jogButtons = mutableListOf<Button>()
    private val jogCancel = Button("■").apply {
        tooltip = Tooltip("Cancel jog (0x85)"); setPrefSize(48.0, 40.0)
        setOnAction { controller.realtime(GrblProtocol.JOG_CANCEL) }
    }

    private val spindleSlider = Slider().apply { id = "spindleSpeed"; isShowTickLabels = true; prefWidth = 230.0 }
    private val spindleValue = Label()
    private val spindleBtn = ToggleButton("Spindle ON").apply { id = "spindleToggle"; maxWidth = Double.MAX_VALUE }

    private val feedOv = Label("100%"); private val rapidOv = Label("100%"); private val spindleOv = Label("100%")
    private val overrideButtons = mutableListOf<Button>()

    // ---- Program
    private val openFileBtn = Button("Open G-code…").apply { id = "machineOpenGCode" }
    private val fromProjectBtn = Button("From project…").apply { id = "machineFromProject" }
    private val programLabel = Label("No program loaded").apply { isWrapText = true; style = "-fx-font-weight: bold;" }
    private val programInfo = Label("").apply { id = "machineProgramInfo"; isWrapText = true }
    private val sendBtn = Button("Send").apply { id = "machineSend"; style = "-fx-font-weight: bold;" }
    private val pauseBtn = Button("Pause").apply { id = "machinePause" }
    private val abortBtn = Button("Abort").apply {
        id = "machineAbort"; style = "-fx-text-fill: white; -fx-background-color: #c62828; -fx-font-weight: bold;"
        tooltip = Tooltip("Stop everything: feed hold → soft reset (stops the spindle) → M5.\n" +
            "Works at any time while connected, also for a manually started spindle.")
    }
    private val progress = ProgressBar(0.0).apply { maxWidth = Double.MAX_VALUE }
    private val progressLabel = Label("")
    private val currentLine = Label("").apply { style = "-fx-font-family: monospace;" }

    // ---- Console
    private val consoleItems = FXCollections.observableArrayList<ConsoleLine>()
    private val console = ListView(consoleItems).apply { id = "machineConsole"; style = "-fx-font-family: monospace;" }
    private val consoleInput = TextField().apply { id = "machineCommand"; promptText = "G-code or \$ command, Enter to send" }
    private val consoleSend = Button("Send")
    private val autoScroll = CheckBox("Autoscroll").apply { isSelected = true }
    private val consoleButtons = mutableListOf<Button>()
    private val history = mutableListOf<String>()
    private var historyPos = 0

    init {
        top = TitledPane("", settingsPanel()).apply {
            id = "machineConnectionSettings"
            textProperty().bind(javafx.beans.binding.Bindings.concat("Connection & GRBL settings  ·  ", connectionLabel.textProperty()))
            isExpanded = true
            isAnimated = false
        }
        left = ScrollPane(controlPanel()).apply {
            isFitToWidth = true
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            prefWidth = 382.0
        }
        center = preview
        right = consolePanel()

        controller.onLog = { text, kind -> log(text, kind) }
        controller.onStatus = ::showStatus
        controller.onProgramChanged = ::refreshProgram
        controller.onProgramError = ::programError
        controller.reportScale = if (settings.reportInches) GrblProtocol.INCH else 1.0

        refreshBtn.setOnAction { refreshPorts() }
        connectBtn.setOnAction { if (port == null) connect() else disconnect() }
        openFileBtn.setOnAction { openProgramFile() }
        fromProjectBtn.isVisible = projectProgram != null; fromProjectBtn.isManaged = projectProgram != null
        fromProjectBtn.setOnAction { projectProgram?.invoke()?.let { (name, src) -> loadProgram(name, src) } }
        sendBtn.setOnAction { runAction { controller.startProgram() } }
        pauseBtn.setOnAction {
            if (controller.programState == GrblController.ProgramState.PAUSED) controller.resumeProgram() else controller.pauseProgram()
        }
        abortBtn.setOnAction { abortAll() }

        refreshPorts()
        applySettingsToControls()
        refreshControls()
        refreshProgram()
    }

    /** Disconnects and stores the settings. Call when the window closes. */
    fun dispose() {
        disconnect()
        MachineSettings.save(settings)
    }

    val isStreaming: Boolean get() = controller.isStreaming

    // ======================================================================= layout

    private fun settingsPanel(): Region {
        val conn = GridPane().apply { hgap = 6.0; vgap = 6.0 }
        conn.addRow(0, Label("Port:"), HBox(4.0, portBox, refreshBtn))
        conn.addRow(1, Label("Baud:"), baudBox)

        val grbl = GridPane().apply { hgap = 6.0; vgap = 6.0 }
        var row = 0
        fun addField(label: String, tip: String, get: (MachineSettings) -> String, set: (MachineSettings, String) -> MachineSettings) {
            val field = numberField(tip, get, set)
            grbl.addRow(row++, Label(label), field)
        }
        addField("Query period, ms:", "Interval between status reports (?)", { it.queryPeriodMs.toString() }) { s, v ->
            s.copy(queryPeriodMs = v.toInt())
        }
        addField("Machine Safe Z (G53), mm:", "Machine Z (G53) used by Safe position and Restore origin — meaningful only after homing.\n" +
            "After homing the top of travel is usually Z0 or slightly below.", { fmt(it.safeZ) }) { s, v -> s.copy(safeZ = num(v)) }
        addField("Safe Z above material, mm:", "Height above work Z0 (material top).\n" +
            "Home, manual XY moves and the Safe Z button raise the spindle to it first.", { fmt(it.liftZ) }) { s, v ->
            s.copy(liftZ = num(v))
        }
        addField("Rapid speed, mm/min:", "G0 speed used for the program time estimate", { fmt(it.rapidSpeed) }) { s, v ->
            s.copy(rapidSpeed = num(v))
        }
        addField("Spindle speed min.:", "Lowest spindle speed (S) — GRBL \$31", { it.spindleMin.toString() }) { s, v ->
            s.copy(spindleMin = v.toInt())
        }
        addField("Spindle speed max.:", "Highest spindle speed (S) — GRBL \$30", { it.spindleMax.toString() }) { s, v ->
            s.copy(spindleMax = v.toInt())
        }
        val probe = TextField().apply {
            promptText = "Command 1; command 2; …"
            tooltip = Tooltip("Sent by the Z-probe button, separated by ';'")
        }
        settingFields += { probe.text = settings.probeCommands }
        fun commitProbe() = updateSettings { it.copy(probeCommands = probe.text.trim()) }
        probe.setOnAction { commitProbe() }
        probe.focusedProperty().addListener { _, _, f -> if (!f) commitProbe() }
        val units = ComboBox(FXCollections.observableArrayList("Metric", "Imperial")).apply {
            tooltip = Tooltip("How GRBL reports positions (\$13). Displayed values are always mm.")
            setOnAction { updateSettings { it.copy(reportInches = value == "Imperial") } }
        }
        settingFields += { units.value = if (settings.reportInches) "Imperial" else "Metric" }
        grbl.addRow(row++, Label("Report units:"), units)
        val switches = CheckBox("Limit switches installed").apply {
            id = "machineLimitSwitches"
            tooltip = Tooltip("On: Home runs the GRBL homing cycle (\$H) — requires switches and \$22=1.\n" +
                "Off: Home returns to work X0 Y0 Z0, lifting Z for the travel.")
            setOnAction { updateSettings { it.copy(limitSwitches = isSelected) } }
        }
        settingFields += { switches.isSelected = settings.limitSwitches }
        grbl.add(switches, 0, row++, 2, 1)
        addField("Platform X, mm:", "Travel area of the platform along X (shown in the preview)", { fmt(it.platformX) }) { s, v ->
            s.copy(platformX = num(v))
        }
        addField("Platform Y, mm:", "Travel area of the platform along Y (shown in the preview)", { fmt(it.platformY) }) { s, v ->
            s.copy(platformY = num(v))
        }
        addField("Platform corner MPos X:", "Machine X of the platform corner with the smallest X/Y.\n" +
            "0 = the spindle was at that corner when the machine was switched on.", { fmt(it.platformCornerX) }) { s, v ->
            s.copy(platformCornerX = num(v))
        }
        addField("Platform corner MPos Y:", "Machine Y of the platform corner with the smallest X/Y.", { fmt(it.platformCornerY) }) { s, v ->
            s.copy(platformCornerY = num(v))
        }
        val cornerBtn = Button("Corner = spindle position").apply {
            tooltip = Tooltip("Jog the spindle to the platform corner with the smallest X and Y (usually front-left),\n" +
                "then press to store its machine position as the platform corner.")
            setOnAction { platformCornerAtSpindle() }
        }
        consoleButtons += cornerBtn
        grbl.add(cornerBtn, 0, row++, 2, 1)
        val liftXy = CheckBox("Lift to Safe Z before XY moves").apply {
            id = "machineLiftBeforeXy"
            tooltip = Tooltip("Jog X/Y and \"move here\" first raise the spindle to Safe Z above the material (never lower it).\n" +
                "Turn off temporarily to position the bit precisely just above a mark.")
            setOnAction { updateSettings { it.copy(liftBeforeXy = isSelected) } }
        }
        settingFields += { liftXy.isSelected = settings.liftBeforeXy }
        grbl.add(liftXy, 0, row++, 2, 1)

        val defaults = Button("Set to defaults").apply {
            setOnAction {
                settings = MachineSettings(port = settings.port, baud = settings.baud)
                saveSettings(); applySettingsToControls()
            }
        }
        val readSettings = Button("Read GRBL \$\$").apply {
            tooltip = Tooltip("Print all GRBL settings in the console")
            setOnAction { controller.command("\$\$") }
        }
        consoleButtons += readSettings

        val box = VBox(8.0,
            FlowPane(24.0, 12.0, VBox(8.0, conn, connectBtn), grbl,
                VBox(8.0, Label("Z-probe commands:"), probe, settingsError, HBox(8.0, defaults, readSettings))),
        ).apply { padding = Insets(10.0) }
        return ScrollPane(box).apply {
            isFitToWidth = true; prefViewportHeight = 208.0; hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
            style = "-fx-background-color: #f5f7f8;"
        }
    }

    private fun controlPanel(): Region {
        // State + coordinates
        val dro = GridPane().apply { hgap = 10.0; vgap = 4.0 }
        dro.addRow(0, Label(""), header("Work"), header("Machine"))
        for (i in 0..2) dro.addRow(i + 1, Label("XYZ"[i].toString()).apply { style = "-fx-font-size: 18px; -fx-font-weight: bold;" },
            workDro[i], machineDro[i])
        val state = VBox(6.0, section("State"), stateLabel, dro, FlowPane(12.0, 4.0, feedLabel, spindleLabel, bufferLabel), pinsLabel)

        // Control buttons
        val control = GridPane().apply { hgap = 6.0; vgap = 6.0 }
        listOf(homeBtn, zeroXyBtn, liftBtn, holdBtn, unlockBtn, zeroZBtn, zeroTestBtn, cycleBtn, resetBtn, probeBtn, restoreBtn, safeBtn, checkBtn)
            .forEachIndexed { i, b -> control.add(b, i % 4, i / 4) }
        repeat(4) { control.columnConstraints += ColumnConstraints().apply { percentWidth = 25.0 } }

        // Jog
        val jog = GridPane().apply { hgap = 4.0; vgap = 4.0 }
        jog.add(jogBtn("Y+", 0, 1, 0), 1, 0); jog.add(jogBtn("X-", -1, 0, 0), 0, 1)
        jog.add(jogCancel, 1, 1)
        jog.add(jogBtn("X+", 1, 0, 0), 2, 1); jog.add(jogBtn("Y-", 0, -1, 0), 1, 2)
        jog.add(jogBtn("Z+", 0, 0, 1), 4, 0); jog.add(jogBtn("Z-", 0, 0, -1), 4, 2)
        jog.add(Region().apply { prefWidth = 10.0 }, 3, 0)
        val jogBox = VBox(6.0, section("Jog"), jog,
            HBox(6.0, Label("Step, mm:"), jogStep).apply { alignment = Pos.CENTER_LEFT },
            HBox(6.0, Label("Feed, mm/min:"), jogFeed).apply { alignment = Pos.CENTER_LEFT })
        jogStep.valueProperty().addListener { _, _, v -> if (v != null && v > 0) updateSettings { it.copy(jogStep = v) } }
        fun commitFeed() {
            val v = jogFeed.text.trim().replace(',', '.').toDoubleOrNull()
            if (v != null && v > 0) { jogFeed.style = ""; updateSettings { it.copy(jogFeed = v) } } else jogFeed.style = INVALID
        }
        jogFeed.setOnAction { commitFeed() }
        jogFeed.focusedProperty().addListener { _, _, f -> if (!f) commitFeed() }

        // Spindle
        spindleSlider.valueProperty().addListener { _, _, v -> spindleValue.text = "${v.toInt()} rpm" }
        spindleSlider.setOnMouseReleased { spindleChanged() }
        spindleSlider.setOnKeyReleased { spindleChanged() }
        spindleBtn.setOnAction {
            if (spindleBtn.isSelected) controller.command("M3S${spindleSlider.value.toInt()}") else controller.command("M5")
        }
        val spindleBox = VBox(6.0, section("Spindle"), spindleSlider, spindleValue, spindleBtn)

        // Overrides
        val ov = GridPane().apply { hgap = 4.0; vgap = 4.0 }
        fun ovRow(r: Int, name: String, value: Label, vararg buttons: Pair<String, Byte>) {
            ov.add(Label(name), 0, r); ov.add(value.apply { minWidth = 44.0; style = "-fx-font-weight: bold;" }, 1, r)
            buttons.forEachIndexed { i, (t, code) ->
                ov.add(Button(t).apply { setOnAction { controller.realtime(code) } }.also { overrideButtons += it }, i + 2, r)
            }
        }
        ovRow(0, "Feed", feedOv, "-10" to GrblProtocol.FEED_OV_MINUS_10, "-1" to GrblProtocol.FEED_OV_MINUS_1,
            "100%" to GrblProtocol.FEED_OV_RESET, "+1" to GrblProtocol.FEED_OV_PLUS_1, "+10" to GrblProtocol.FEED_OV_PLUS_10)
        ovRow(1, "Rapid", rapidOv, "25%" to GrblProtocol.RAPID_OV_25, "50%" to GrblProtocol.RAPID_OV_50,
            "100%" to GrblProtocol.RAPID_OV_100)
        ovRow(2, "Spindle", spindleOv, "-10" to GrblProtocol.SPINDLE_OV_MINUS_10, "-1" to GrblProtocol.SPINDLE_OV_MINUS_1,
            "100%" to GrblProtocol.SPINDLE_OV_RESET, "+1" to GrblProtocol.SPINDLE_OV_PLUS_1, "+10" to GrblProtocol.SPINDLE_OV_PLUS_10)
        val ovBox = VBox(6.0, section("Overrides"), ov)

        val middle = FlowPane(24.0, 12.0, jogBox, spindleBox, ovBox)
        return VBox(10.0, state, Separator(), section("Control"), control, Separator(), middle).apply {
            padding = Insets(10.0)
        }
    }

    private fun consolePanel(): Region {
        console.setCellFactory {
            object : ListCell<ConsoleLine>() {
                override fun updateItem(item: ConsoleLine?, empty: Boolean) {
                    super.updateItem(item, empty)
                    text = item?.text
                    style = when (item?.kind) {
                        GrblController.LogKind.SENT -> "-fx-text-fill: #1565c0;"
                        GrblController.LogKind.ERROR -> "-fx-text-fill: #c62828; -fx-font-weight: bold;"
                        GrblController.LogKind.INFO -> "-fx-text-fill: #2e7d32;"
                        else -> ""
                    }
                }
            }
        }
        VBox.setVgrow(console, Priority.ALWAYS)
        HBox.setHgrow(consoleInput, Priority.ALWAYS)
        consoleInput.setOnAction { sendConsole() }
        consoleSend.setOnAction { sendConsole() }
        consoleInput.setOnKeyPressed { e ->
            if (history.isEmpty()) return@setOnKeyPressed
            when (e.code) {
                KeyCode.UP -> { historyPos = (historyPos - 1).coerceAtLeast(0); consoleInput.text = history[historyPos]; e.consume() }
                KeyCode.DOWN -> {
                    historyPos = (historyPos + 1).coerceAtMost(history.size)
                    consoleInput.text = history.getOrElse(historyPos) { "" }; e.consume()
                }
                else -> {}
            }
            consoleInput.end()
        }
        fun quick(cmd: String, tip: String) = Button(cmd).apply {
            tooltip = Tooltip(tip); setOnAction { controller.command(cmd) }
        }.also { consoleButtons += it }
        val clear = Button("Clear").apply { setOnAction { consoleItems.clear() } }
        val quickRow = HBox(4.0, quick("\$G", "Parser state"), quick("\$#", "Coordinate offsets"),
            quick("\$I", "Build info"), quick("\$N", "Startup blocks"), Region().also { HBox.setHgrow(it, Priority.ALWAYS) }, clear)
        listOf(sendBtn, pauseBtn, abortBtn).forEach { it.prefWidth = 90.0 }
        val programBox = VBox(6.0, section("Program"), HBox(8.0, openFileBtn, fromProjectBtn), programLabel, programInfo,
            HBox(8.0, sendBtn, pauseBtn, abortBtn), progress, progressLabel, currentLine, Separator())
        return VBox(6.0, programBox, HBox(8.0, section("Console"), Region().also { HBox.setHgrow(it, Priority.ALWAYS) }, autoScroll),
            console, HBox(6.0, consoleInput, consoleSend), quickRow).apply {
            padding = Insets(10.0); prefWidth = 350.0
        }
    }

    // ======================================================================= connection

    private fun refreshPorts() {
        val current = portBox.editor.text.ifBlank { settings.port }
        val ports = runCatching { SerialGrblPort.availablePorts() }.getOrElse {
            log("Cannot list serial ports: ${it.message}", GrblController.LogKind.ERROR); emptyList()
        }
        portBox.items.setAll(ports.map { it.name })
        portBox.value = current.ifBlank { ports.firstOrNull()?.name ?: "" }
        portBox.tooltip = Tooltip(if (ports.isEmpty()) "No serial ports found" else ports.joinToString("\n"))
    }

    private fun connect() {
        val name = (portBox.editor.text ?: "").trim().substringBefore(' ')
        val baud = baudBox.editor.text.trim().toIntOrNull()
        if (name.isEmpty() || baud == null || baud <= 0) {
            connectionLabel.text = "Choose a port and a baud rate."; return
        }
        val link = SerialGrblPort(name, baud,
            onLine = { line -> Platform.runLater { if (port != null) controller.onLine(line) } },
            onClosed = { failure -> if (failure != null) Platform.runLater { connectionLost(failure) } })
        try {
            link.open()
        } catch (e: Exception) {
            connectionLabel.text = e.message ?: "Cannot open $name."
            log(connectionLabel.text, GrblController.LogKind.ERROR)
            return
        }
        port = link
        updateSettings { it.copy(port = name, baud = baud) }
        controller.resetConnection()
        connectionLabel.text = "Connected: $name @ $baud"
        (top as TitledPane).isExpanded = false
        log("Connected to $name at $baud baud", GrblController.LogKind.INFO)
        restartPolling()
        // Most boards reset on connect and print the GRBL banner; ask for it otherwise.
        PauseTransition(Duration.seconds(2.5)).apply {
            setOnFinished { if (port === link && controller.grblVersion == null) controller.realtime(GrblProtocol.SOFT_RESET) }
        }.play()
        refreshControls()
    }

    private fun disconnect() {
        val link = port ?: return
        poll.stop()
        port = null
        controller.resetConnection()
        preview.showPosition(null, null)
        runCatching { link.close() }
        connectionLabel.text = "Disconnected"
        stateLabel.text = "—"; stateLabel.style = stateStyle("#90a4ae")
        log("Disconnected from ${link.portName}", GrblController.LogKind.INFO)
        refreshControls()
    }

    private fun connectionLost(reason: String?) {
        if (port == null) return
        disconnect()
        connectionLabel.text = reason ?: "Connection lost."
        log(connectionLabel.text, GrblController.LogKind.ERROR)
    }

    private fun restartPolling() {
        poll.stop()
        poll.keyFrames.setAll(KeyFrame(Duration.millis(settings.queryPeriodMs.toDouble()), {
            if (port != null) controller.realtime(GrblProtocol.STATUS_QUERY)
        }))
        if (port != null) poll.play()
    }

    // ======================================================================= machine actions

    /** `$H`, with a warning when a work zero was set before homing (it would point at the wrong place afterwards). */
    private fun home() {
        if (!settings.limitSwitches) {
            // No switches: "home" is the work zero X0 Y0. Rise to Safe Z first (never down) and stay there;
            // use Zero test to go down to Z0.
            val z = controller.lastStatus?.work?.z
            if (z == null) {
                alert(Alert.AlertType.WARNING, "Position unknown", "Wait for GRBL to report its position, then press Home again.")
                return
            }
            if (z < settings.liftZ - GrblController.LIFT_TOLERANCE) controller.command("G21G90G0Z${fmt(settings.liftZ)}")
            controller.command("G21G90G0X0Y0")
            return
        }
        if (controller.workZeroSinceHoming) {
            val home = ButtonType("Home anyway");
            val choice = Alert(Alert.AlertType.WARNING,
                "Homing raises Z to its limit switch and redefines the machine coordinates.\n\n" +
                    "The work zero you set before homing will NOT match the material afterwards — " +
                    "set Zero XY / Zero Z again after homing.\n\n" +
                    "Correct order: Home → jog to the material → Zero XY / Zero Z → Send.",
                home, ButtonType.CANCEL).apply {
                initOwner(scene?.window); headerText = "Work zero was set before homing"
            }.showAndWait().orElse(ButtonType.CANCEL)
            if (choice != home) return
        }
        controller.command("\$H")
    }

    private fun restoreOrigin() {
        controller.command("G21G90G53G0Z${fmt(settings.safeZ)}")
        controller.command("G21G90G0X0Y0")
        controller.command("G21G90G0Z0")
    }

    /** Abort: stop motion and the spindle. If the feed hold does not finish within 1 s, reset anyway. */
    private fun abortAll() {
        controller.abort()
        spindleBtn.isSelected = false
        PauseTransition(Duration.seconds(1.0)).apply { setOnFinished { if (port != null) controller.completeAbort() } }.play()
    }

    private fun probeZ() {
        val commands = settings.probeCommandList
        if (commands.isEmpty()) return
        val go = ButtonType("Probe")
        val choice = Alert(Alert.AlertType.CONFIRMATION,
            "Z will move DOWN until the bit touches the touch plate (G38.2).\n\n" +
                "• The plate is under the bit and its wire is on the GRBL probe pin (A5)\n" +
                "• The clip is attached to the bit\n" +
                "• Spindle is OFF\n\nWithout a touch plate the bit plunges into the material.\n\n" +
                commands.joinToString("\n"),
            go, ButtonType.CANCEL).apply {
            initOwner(scene?.window); headerText = "Z-probe with a touch plate"
        }.showAndWait().orElse(ButtonType.CANCEL)
        if (choice == go) commands.forEach { controller.command(it) }
    }

    private fun safePosition() = controller.command("G21G90G53G0Z${fmt(settings.safeZ)}")

    private fun jog(dx: Int, dy: Int, dz: Int) {
        val step = jogStep.value ?: settings.jogStep
        val axes = buildString {
            if (dx != 0) append("X").append(fmt(dx * step))
            if (dy != 0) append("Y").append(fmt(dy * step))
            if (dz != 0) append("Z").append(fmt(dz * step))
        }
        if ((dx != 0 || dy != 0) && settings.liftBeforeXy) {
            val xyNow = try { controller.liftBeforeXy(settings.liftZ, fmt(settings.jogFeed)) } catch (e: IllegalStateException) {
                log(e.message ?: "Position unknown.", GrblController.LogKind.ERROR); return
            }
            if (!xyNow) { log("Lifted to Safe Z — press the XY jog again (GRBL 0.9 jogs one move at a time).", GrblController.LogKind.INFO); return }
        }
        controller.jog(axes, fmt(settings.jogFeed))
    }

    /** The spindle's current machine X/Y becomes the platform corner (min X, min Y). */
    private fun platformCornerAtSpindle() {
        val m = controller.lastStatus?.machine
        if (port == null || m == null) {
            alert(Alert.AlertType.WARNING, "Position unknown", "Connect and wait for GRBL to report its position.")
            return
        }
        if (updateSettings { it.copy(platformCornerX = m.x, platformCornerY = m.y) }) {
            applySettingsToControls()
            log("Platform corner set at machine X ${fmt(m.x)} Y ${fmt(m.y)}", GrblController.LogKind.INFO)
        }
    }

    private fun showPlatform() = preview.showPlatform(MachinePreview.Platform(
        javafx.geometry.Point2D(settings.platformX, settings.platformY),
        javafx.geometry.Point2D(settings.platformCornerX, settings.platformCornerY)))

    /** Go down to work Z0 at the current X/Y to check that the bit has not moved in the collet. */
    private fun zeroTest() {
        val z = controller.lastStatus?.work?.z
        if (z == null) {
            alert(Alert.AlertType.WARNING, "Position unknown", "Wait for GRBL to report its position, then try again.")
            return
        }
        if (z > 1.0) controller.command("G21G90G0Z1")
        controller.command("G21G90G1Z0F$ZERO_TEST_FEED")
        log("Zero test: the tip should just touch the material. If not, re-run Zero Z.", GrblController.LogKind.INFO)
    }

    private fun spindleChanged() {
        val v = spindleSlider.value.toInt()
        updateSettings { it.copy(spindleSpeed = v) }
        if (spindleBtn.isSelected && port != null && !controller.isStreaming) controller.command("S$v")
    }

    private fun sendConsole() {
        val text = consoleInput.text.trim()
        if (text.isEmpty() || port == null) return
        if (history.lastOrNull() != text) history += text
        historyPos = history.size
        consoleInput.clear()
        when (text) {
            "?" -> controller.realtime(GrblProtocol.STATUS_QUERY)
            "!" -> controller.realtime(GrblProtocol.FEED_HOLD)
            "~" -> controller.realtime(GrblProtocol.CYCLE_START)
            else -> runAction { controller.command(text) }
        }
    }

    // ======================================================================= program

    private fun openProgramFile() {
        val chooser = FileChooser().apply {
            title = "Open G-code"
            extensionFilters.addAll(
                FileChooser.ExtensionFilter("G-code (*.nc, *.gcode, *.ngc, *.tap, *.txt)", "*.nc", "*.gcode", "*.ngc", "*.tap", "*.txt"),
                FileChooser.ExtensionFilter("All files", "*.*"))
            lastDir?.takeIf { it.isDirectory }?.let { initialDirectory = it }
        }
        val file = chooser.showOpenDialog(scene?.window) ?: return
        lastDir = file.parentFile
        try { loadProgram(file.name, file.readText()) } catch (e: Exception) {
            alert(Alert.AlertType.ERROR, "Cannot open ${file.name}", e.message ?: "Read failed.")
        }
    }

    fun loadProgram(name: String, source: String) {
        val previous = programSource
        programSource = source
        try {
            controller.loadProgram(name, source)
            preview.showProgram(if (controller.program.isEmpty()) null else runCatching { GCodeSimulation.parse(source, settings.rapidSpeed) })
        } catch (e: Exception) {
            programSource = previous
            alert(Alert.AlertType.WARNING, "Cannot load $name", e.message ?: e.toString())
        }
    }

    private fun programError(index: Int, line: String, error: String) {
        val cont = ButtonType("Continue"); val stop = ButtonType("Abort")
        val choice = Alert(Alert.AlertType.WARNING, "Line ${index + 1}: $line\n$error\n\nStreaming is paused.", cont, stop).apply {
            initOwner(scene?.window); headerText = "GRBL rejected a program line"
        }.showAndWait().orElse(stop)
        if (choice == cont) controller.resumeProgram() else abortAll()
    }

    private fun refreshProgram() {
        val c = controller
        val total = c.program.size
        programLabel.text = if (total == 0) "No program loaded" else c.programName
        if (total > 0 && c.programState == GrblController.ProgramState.READY && c.programAcked == 0) {
            val est = runCatching { GCodeSimulation.parse(programSource, settings.rapidSpeed).totalSeconds }.getOrNull()
            programInfo.text = "$total lines" + (est?.let { " · estimated ${time(it)} (no acceleration)" } ?: "")
        }
        progress.progress = if (total == 0) 0.0 else c.programAcked.toDouble() / total
        val elapsed = when (c.programState) {
            GrblController.ProgramState.RUNNING, GrblController.ProgramState.PAUSED -> (System.nanoTime() - c.programStartedNanos) / 1e9
            GrblController.ProgramState.FINISHED -> (c.programFinishedNanos - c.programStartedNanos) / 1e9
            else -> null
        }
        progressLabel.text = if (total == 0) "" else "${c.programAcked} / $total lines" +
            (elapsed?.let { " · elapsed ${time(it)}" } ?: "") +
            when (c.programState) {
                GrblController.ProgramState.PAUSED -> " · PAUSED"
                GrblController.ProgramState.FINISHED -> " · finished"
                else -> ""
            }
        currentLine.text = if (c.isStreaming) c.program.getOrNull(c.programAcked)?.let { "> $it" } ?: "" else ""
        pauseBtn.text = if (c.programState == GrblController.ProgramState.PAUSED) "Resume" else "Pause"
        refreshControls()
    }

    // ======================================================================= status

    private fun showStatus(s: GrblStatus) {
        preview.showPosition(s, controller.homeMachinePosition)
        stateLabel.text = s.state
        stateLabel.style = stateStyle(when (s.baseState) {
            "Idle" -> "#2e7d32"; "Run" -> "#1565c0"; "Jog" -> "#00838f"; "Hold" -> "#f9a825"
            "Alarm" -> "#c62828"; "Door" -> "#ef6c00"; "Check" -> "#6d4c41"; "Home" -> "#5e35b1"
            else -> "#546e7a"
        })
        s.work?.let { w -> listOf(w.x, w.y, w.z).forEachIndexed { i, v -> workDro[i].text = coord(v) } }
        s.machine?.let { m -> listOf(m.x, m.y, m.z).forEachIndexed { i, v -> machineDro[i].text = coord(v) } }
        s.feed?.let { feedLabel.text = "Feed: ${it.toInt()} mm/min" }
        s.spindle?.let { spindleLabel.text = "Spindle: ${it.toInt()} rpm" }
        s.buffer?.let { bufferLabel.text = "Planner: ${it[0]} · RX: ${it[1]}" }
        pinsLabel.text = s.pins?.let { "Pins: $it" } ?: ""
        s.overrides?.let { feedOv.text = "${it[0]}%"; rapidOv.text = "${it[1]}%"; spindleOv.text = "${it[2]}%" }
        checkBtn.isSelected = s.baseState == "Check"
        refreshControls()
        if (controller.isStreaming) refreshProgram()
    }

    private fun refreshControls() {
        val connected = port != null
        val streaming = controller.isStreaming
        val idleOps = !connected || streaming
        jogCancel.isDisable = idleOps || controller.usesLegacyJog
        jogFeed.isDisable = controller.usesLegacyJog
        portBox.isDisable = connected; baudBox.isDisable = connected; refreshBtn.isDisable = connected
        connectBtn.text = if (connected) "Disconnect" else "Connect"
        connectBtn.isDisable = streaming
        (listOf<Control>(homeBtn, unlockBtn, zeroXyBtn, zeroZBtn, liftBtn, zeroTestBtn, restoreBtn, safeBtn, probeBtn, checkBtn, spindleBtn,
            consoleInput, consoleSend) + consoleButtons).forEach { it.isDisable = idleOps }
        jogButtons.forEach { it.isDisable = idleOps || (controller.usesLegacyJog && controller.lastStatus?.baseState != "Idle") }
        listOf(resetBtn, holdBtn, cycleBtn).forEach { it.isDisable = !connected }
        overrideButtons.forEach { it.isDisable = !connected }
        val ready = controller.programState == GrblController.ProgramState.READY ||
            controller.programState == GrblController.ProgramState.FINISHED
        sendBtn.isDisable = !connected || streaming || !ready
        pauseBtn.isDisable = !connected || !streaming
        abortBtn.isDisable = !connected
        openFileBtn.isDisable = streaming; fromProjectBtn.isDisable = streaming
    }

    // ======================================================================= settings

    private fun applySettingsToControls() {
        val current = portBox.value
        if (current.isNullOrBlank() && settings.port.isNotBlank()) portBox.value = settings.port
        baudBox.value = settings.baud
        jogStep.value = settings.jogStep
        jogFeed.text = fmt(settings.jogFeed); jogFeed.style = ""
        spindleSlider.min = settings.spindleMin.toDouble()
        spindleSlider.max = settings.spindleMax.toDouble()
        spindleSlider.majorTickUnit = ((settings.spindleMax - settings.spindleMin) / 2.0).coerceAtLeast(1.0)
        spindleSlider.value = settings.spindleSpeed.toDouble().coerceIn(spindleSlider.min, spindleSlider.max)
        spindleValue.text = "${spindleSlider.value.toInt()} rpm"
        controller.reportScale = if (settings.reportInches) GrblProtocol.INCH else 1.0
        settingFields.forEach { it() }
        showPlatform()
        settingsError.text = ""
    }

    private fun updateSettings(change: (MachineSettings) -> MachineSettings): Boolean {
        val next = try { change(settings).validate() } catch (e: Exception) {
            settingsError.text = e.message ?: "Invalid value."; return false
        }
        if (next == settings) { settingsError.text = ""; return true }
        val periodChanged = next.queryPeriodMs != settings.queryPeriodMs
        val spindleRange = next.spindleMin != settings.spindleMin || next.spindleMax != settings.spindleMax ||
            next.liftZ != settings.liftZ || next.limitSwitches != settings.limitSwitches // button labels/tooltips
        settings = next
        settingsError.text = ""
        controller.reportScale = if (settings.reportInches) GrblProtocol.INCH else 1.0
        if (periodChanged) restartPolling()
        if (spindleRange) applySettingsToControls()
        if (controller.programState == GrblController.ProgramState.READY) refreshProgram()
        showPlatform()
        saveSettings()
        return true
    }

    private fun saveSettings() = MachineSettings.save(settings)

    private fun numberField(tip: String, get: (MachineSettings) -> String, set: (MachineSettings, String) -> MachineSettings) =
        TextField().apply {
            prefColumnCount = 8; alignment = Pos.CENTER_RIGHT; tooltip = Tooltip(tip)
            settingFields += { text = get(settings); style = "" }
            fun commit() {
                val ok = updateSettings { s -> set(s, text.trim().replace(',', '.')) }
                style = if (ok) "" else INVALID
                if (ok) text = get(settings)
            }
            setOnAction { commit() }
            focusedProperty().addListener { _, _, f -> if (!f) commit() }
        }.also { GridPane.setHalignment(it, HPos.RIGHT) }

    // ======================================================================= helpers

    private fun log(text: String, kind: GrblController.LogKind) {
        consoleItems += ConsoleLine(text, kind)
        if (consoleItems.size > MAX_CONSOLE) consoleItems.remove(0, consoleItems.size - MAX_CONSOLE)
        if (autoScroll.isSelected) console.scrollTo(consoleItems.size - 1)
    }

    private fun runAction(action: () -> Unit) {
        try { action() } catch (e: Exception) { alert(Alert.AlertType.WARNING, "Cannot do that now", e.message ?: e.toString()) }
    }

    private fun alert(type: Alert.AlertType, header: String, text: String) {
        Alert(type, text).apply { initOwner(scene?.window); headerText = header }.showAndWait()
    }

    private fun btn(text: String, tip: String, action: () -> Unit) = Button(text).apply {
        tooltip = Tooltip(tip); maxWidth = Double.MAX_VALUE; setOnAction { action() }
    }

    private fun jogBtn(text: String, dx: Int, dy: Int, dz: Int) = Button(text).apply {
        setPrefSize(48.0, 40.0); style = "-fx-font-weight: bold;"
        tooltip = Tooltip("Jog $text by the step"); setOnAction { jog(dx, dy, dz) }
    }.also { jogButtons += it }

    private fun section(text: String) = Label(text).apply { style = "-fx-font-weight: bold; -fx-font-size: 14px;" }
    private fun header(text: String) = Label(text).apply { style = "-fx-text-fill: #607d8b;" }
    private fun droLabel(small: Boolean = false) = Label(coord(0.0)).apply {
        minWidth = if (small) 100.0 else 130.0; alignment = Pos.CENTER_RIGHT
        style = "-fx-font-family: monospace; -fx-font-size: ${if (small) 14 else 22}px;" +
            (if (small) " -fx-text-fill: #607d8b;" else " -fx-font-weight: bold;")
    }

    private fun stateStyle(color: String) =
        "-fx-background-color: $color; -fx-text-fill: white; -fx-font-size: 20px; -fx-font-weight: bold;" +
            " -fx-padding: 6 12 6 12; -fx-background-radius: 4;"

    private fun num(s: String) = s.toDoubleOrNull() ?: throw IllegalArgumentException("Enter a number.")

    companion object {
        private const val MAX_CONSOLE = 1500
        /** Feed for the last millimetre of Zero test, mm/min. */
        private const val ZERO_TEST_FEED = 200
        private const val INVALID = "-fx-border-color: #d32f2f;"
        fun fmt(v: Double): String = String.format(Locale.ROOT, "%.3f", v).trimEnd('0').trimEnd('.').ifEmpty { "0" }
            .let { if (it == "-0") "0" else it }
        private fun coord(v: Double) = String.format(Locale.ROOT, "%.3f", v)
        private fun time(seconds: Double): String {
            val s = seconds.toLong()
            return "%02d:%02d:%02d".format(Locale.ROOT, s / 3600, (s / 60) % 60, s % 60)
        }
    }
}
