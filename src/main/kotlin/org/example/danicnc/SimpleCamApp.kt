package org.example.danicnc

import javafx.application.Application
import javafx.beans.property.ReadOnlyObjectWrapper
import javafx.beans.property.ReadOnlyStringWrapper
import javafx.collections.FXCollections
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.Scene
import javafx.scene.control.Alert
import javafx.scene.control.Button
import javafx.scene.control.CheckBox
import javafx.scene.control.ChoiceDialog
import javafx.scene.control.ComboBox
import javafx.scene.control.TextField
import javafx.scene.control.TextInputDialog
import javafx.scene.control.Label
import javafx.scene.control.Separator
import javafx.scene.control.ScrollPane
import javafx.scene.control.TableCell
import javafx.scene.control.TableColumn
import javafx.scene.control.TableView
import javafx.scene.control.ToolBar
import javafx.scene.control.Tooltip
import javafx.scene.control.ButtonType
import javafx.scene.control.Menu
import javafx.scene.control.MenuBar
import javafx.scene.control.MenuItem
import javafx.scene.control.SeparatorMenuItem
import javafx.scene.input.KeyCombination
import javafx.scene.layout.BorderPane
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.scene.layout.Region
import javafx.scene.layout.VBox
import javafx.scene.paint.Color
import javafx.scene.shape.Line
import javafx.stage.FileChooser
import javafx.stage.Stage
import java.io.File
import java.util.Locale

/** SimpleCAM 1830 — основен прозорец. */
class SimpleCamApp : Application() {

    private val workArea = WorkArea()
    private val sizeLabel = Label("No drawing")
    private val fileLabel = Label("")
    private val docLabel = Label("")
    private val countLabel = Label("")
    private val cursorLabel = Label("")
    private val zoomLabel = Label("")
    private val selSummary = Label("Nothing selected")
    private val selRows = FXCollections.observableArrayList<Contour>()
    private val clearBtn = Button("Clear Selection")
    private val xField = TextField().apply { id = "selectionX"; prefColumnCount = 10 }
    private val yField = TextField().apply { id = "selectionY"; prefColumnCount = 10 }
    private val positionBtn = Button("Apply X/Y").apply { id = "applyPosition" }
    private val positionError = Label().apply { style = "-fx-text-fill: #b71c1c;"; isWrapText = true }
    private val cutSettingsPanel = CutSettingsPanel()
    private val previewStatus = Label("Toolpath: cutter centre").apply {
        id = "previewStatus"; isWrapText = true; style = "-fx-text-fill: #d5006d;"
    }
    private val recentFiles = RecentFiles()
    /** Last folder of any Open/Save dialog; persisted so the next session starts there. */
    private var lastDir: File?
        get() = recentFiles.lastDir
        set(value) { recentFiles.lastDir = value }
    private val recentMenu = Menu("Open Recent").apply { id = "openRecent" }
    private var projectFile: File? = null
    private var sourceName = ""
    private var svgCurveStepMm = ContourBuilder.DEFAULT_FLATTEN_STEP_MM
    private var unsavedChanges = false
    private var installingProject = false
    private var syncWorkspaceControls: () -> Unit = {}
    /** Safe travel height above Z0 (material top), mm. Saved with the project. */
    private var safeZMm = GCodeExporter.DEFAULT_SAFE_Z_MM
    private lateinit var stage: Stage
    private val aboutDialog = AboutSimpleCam { hostServices.showDocument(it) }

    override fun start(stage: Stage) {
        this.stage = stage
        workArea.onExportSelected = { exportGCode(ExportScope.SELECTED) }
        cutSettingsPanel.onCombinedOperation = { contours ->
            val name = (projectFile?.name ?: sourceName).substringBeforeLast('.').ifBlank { "project" }
            val sources = contours.map { it.source }.toSet()
            val selectedShapes = workArea.projectContours.filter { it.source in sources }
            PocketContourDialog(stage, selectedShapes, name, safeZMm).showAndWait()
        }

        val openBtn = Button("Open SVG").apply { setOnAction { openSvg() } }
        val openProjectBtn = Button("Open Project").apply { id="openProject"; setOnAction { openProject() } }
        val saveProjectBtn = Button("Save Project").apply { id="saveProject"; setOnAction { saveProject() } }
        val exportBtn = Button("Export G-code").apply { id = "exportGCode"; setOnAction { exportGCode() } }
        val simulateBtn = Button("Simulate G-code").apply { id = "simulateGCode"; setOnAction { simulateGCode() } }
        val machineBtn = Button("Machine (Serial)").apply {
            id = "machineControl"
            tooltip = Tooltip("Connect to the CNC 1830 (GRBL) over a serial port: jog, zero, home and send G-code")
            setOnAction { showMachineControl() }
        }
        val fitBtn = Button("Fit").apply { setOnAction { workArea.fit() } }
        clearBtn.setOnAction { workArea.clearSelection() }
        clearBtn.isDisable = true
        sizeLabel.style = "-fx-font-weight: bold; -fx-font-size: 13px;"
        val snap = CheckBox("Snap to Grid").apply {
            id="snapToGrid"
            isSelected = workArea.snapToGrid
            setOnAction { workArea.snapToGrid = isSelected; markProjectChanged() }
        }
        val grid = ComboBox<Double>(FXCollections.observableArrayList(1.0, 5.0, 10.0)).apply {
            id="gridStep"
            value = workArea.gridStep
            setOnAction { workArea.gridStep = value; markProjectChanged() }
        }
        val preview = CheckBox("Preview ON/OFF").apply {
            id = "previewToggle"; isSelected = workArea.previewVisible
            setOnAction { workArea.previewVisible = isSelected; markProjectChanged() }
        }
        val safeZ = TextField(safeZMm.toString()).apply {
            id = "safeZ"; prefColumnCount = 4
            tooltip = Tooltip("Safe travel height above the material top (Z0).\n" +
                "The cutter moves between cuts at this height and drops to Z0 at each start point.")
            fun commit() {
                val v = text.trim().replace(',', '.').toDoubleOrNull()
                if (v != null && runCatching { GCodeExporter.validateSafeZ(v) }.isSuccess) {
                    if (v != safeZMm) { safeZMm = v; markProjectChanged() }
                    text = safeZMm.toString(); style = ""
                } else style = "-fx-border-color: #d32f2f;"
            }
            setOnAction { commit() }
            focusedProperty().addListener { _, _, focused -> if (!focused) commit() }
        }
        workArea.onPreviewChanged = { result ->
            markProjectChanged()
            previewStatus.text = if (result.warnings.isEmpty()) "Toolpath: ${result.paths.size} XY path(s) — cutter centre"
                else result.warnings.joinToString("\n")
        }
        syncWorkspaceControls = {
            snap.isSelected=workArea.snapToGrid
            grid.value=workArea.gridStep
            preview.isSelected=workArea.previewVisible
            safeZ.text=safeZMm.toString(); safeZ.style=""
        }
        val aboutBtn = Button("About SimpleCAM").apply {
            id = "aboutSimpleCAM"
            setOnAction { aboutDialog.show(stage) }
        }
        val toolBar = ToolBar(openBtn, openProjectBtn, saveProjectBtn, exportBtn, simulateBtn, machineBtn, fitBtn, Separator(), clearBtn, Separator(), preview, snap,
            Label("Grid, mm:"), grid, Separator(), Label("Safe Z, mm:"), safeZ, Separator(), sizeLabel, Separator(), aboutBtn)

        val spacer = Region().also { HBox.setHgrow(it, Priority.ALWAYS) }
        val statusBar = HBox(16.0, fileLabel, docLabel, countLabel, spacer, cursorLabel, zoomLabel).apply {
            alignment = Pos.CENTER_LEFT
            padding = Insets(4.0, 10.0, 4.0, 10.0)
            style = "-fx-background-color: #eceff1; -fx-border-color: #cfd8dc; -fx-border-width: 1 0 0 0;"
        }
        cursorLabel.minWidth = 190.0
        zoomLabel.minWidth = 90.0

        workArea.cursorMm.addListener { _, _, p ->
            cursorLabel.text = p?.let { "X: ${mm(it.x)}  Y: ${mm(it.y)} mm" } ?: ""
        }
        workArea.zoomPercent.addListener { _, _, z -> zoomLabel.text = "Zoom: %.0f%%".format(Locale.ROOT, z) }
        workArea.onSelectionChanged = ::selectionChanged
        workArea.onGeometryMoved = ::updatePosition

        val root = BorderPane(workArea, VBox(createFileMenu(),toolBar), createSelectionPanel(), statusBar, null)
        refreshRecentMenu()
        stage.title = "SimpleCAM 1830"
        stage.scene = Scene(root, 1280.0, 800.0)
        stage.minWidth = 800.0
        stage.minHeight = 500.0
        stage.setOnCloseRequest {
            if(!confirmMachineClose() || !confirmSaveChanges()) it.consume()
            else machineStage?.let { m -> m.hide() }
        }
        stage.show()

        // по желание: файл от командния ред
        parameters?.raw?.firstOrNull()?.let { loadFile(File(it)) }
    }

    private fun createSelectionPanel(): ScrollPane {
        val title = Label("Selection").apply { style = "-fx-font-weight: bold; -fx-font-size: 13px;" }

        val table = TableView(selRows).apply {
            prefHeight = 120.0
            minHeight = 90.0
            placeholder = Label("Click a contour to select it.\nShift/Ctrl + Click to add or remove.\nDrag a box: → enclosed, ← touched.").apply {
                style = "-fx-text-fill: #78909c;"
            }
            columnResizePolicy = TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN
            columns.addAll(
                column("#", 36.0) { it.id.toString() },
                column("Element", 110.0) { it.source },
                statusColumn(),
                column("Length, mm", 90.0) { mm(it.length) }.apply { style = "-fx-alignment: CENTER-RIGHT;" },
            )
        }
        VBox.setVgrow(table, Priority.ALWAYS)

        val legend = VBox(4.0,
            legendRow(WorkArea.CLOSED_COLOR, "Closed contour"),
            legendRow(WorkArea.OPEN_COLOR, "Open contour (○ = end points)"),
            legendRow(WorkArea.SELECTED_COLOR, "Selected"),
            legendRow(WorkArea.TOOLPATH_COLOR, "Toolpath — cutter centre (dashed)"),
        )

        positionBtn.setOnAction { applyPosition() }
        xField.setOnAction { applyPosition() }
        yField.setOnAction { applyPosition() }
        updatePosition()
        val position = VBox(6.0, Label("Position — bottom-left corner, mm"),
            HBox(8.0, Label("X:"), xField), HBox(8.0, Label("Y:"), yField), positionBtn, positionError)

        val content = VBox(8.0, title, table, selSummary, Separator(), position,
            Separator(), cutSettingsPanel, previewStatus, Separator(), legend).apply {
            padding = Insets(10.0)
            prefWidth = 340.0
            style = "-fx-background-color: #f5f7f8; -fx-border-color: #cfd8dc; -fx-border-width: 0 0 0 1;"
        }
        return ScrollPane(content).apply {
            isFitToWidth = true
            prefWidth = 360.0
            hbarPolicy = ScrollPane.ScrollBarPolicy.NEVER
        }
    }

    private fun column(name: String, width: Double, value: (Contour) -> String) =
        TableColumn<Contour, String>(name).apply {
            prefWidth = width
            isSortable = false
            setCellValueFactory { ReadOnlyStringWrapper(value(it.value)) }
        }

    private fun statusColumn() = TableColumn<Contour, Contour>("Type").apply {
        prefWidth = 70.0
        isSortable = false
        setCellValueFactory { ReadOnlyObjectWrapper(it.value) }
        setCellFactory {
            object : TableCell<Contour, Contour>() {
                override fun updateItem(item: Contour?, empty: Boolean) {
                    super.updateItem(item, empty)
                    if (empty || item == null) { text = null; style = ""; return }
                    text = if (item.closed) "Closed" else "Open"
                    style = "-fx-font-weight: bold; -fx-text-fill: " +
                        (if (item.closed) "#1565c0" else "#8e24aa") + ";"
                }
            }
        }
    }

    private fun legendRow(color: Color, text: String) =
        HBox(8.0, Line(0.0, 0.0, 22.0, 0.0).apply { stroke = color; strokeWidth = 3.0 }, Label(text)).apply {
            alignment = Pos.CENTER_LEFT
        }

    private fun selectionChanged(sel: List<Contour>) {
        cutSettingsPanel.showSelection(sel)
        updatePosition()
        selRows.setAll(sel)
        clearBtn.isDisable = sel.isEmpty()
        selSummary.text = if (sel.isEmpty()) "Nothing selected" else {
            val closed = sel.count { it.closed }
            "Selected: ${sel.size}  (closed $closed, open ${sel.size - closed})\n" +
                "Total length: ${mm(sel.sumOf { it.length })} mm"
        }
    }

    private fun updatePosition() {
        val b = workArea.selectionBounds
        xField.isDisable = b == null
        yField.isDisable = b == null
        positionBtn.isDisable = b == null
        xField.text = b?.minX?.toString() ?: ""
        yField.text = b?.minY?.toString() ?: ""
        positionError.text = ""
    }

    private fun applyPosition() {
        val x = xField.text.trim().replace(',', '.').toDoubleOrNull()
        val y = yField.text.trim().replace(',', '.').toDoubleOrNull()
        if (x == null || y == null || !x.isFinite() || !y.isFinite()) {
            positionError.text = "Enter finite X and Y coordinates in mm."
            return
        }
        workArea.moveSelectionTo(x, y)
    }

    private fun openSvg() {
        val chooser = FileChooser().apply {
            title = "Open SVG"
            extensionFilters.add(FileChooser.ExtensionFilter("SVG files (*.svg)", "*.svg"))
            lastDir?.takeIf { it.isDirectory }?.let { initialDirectory = it }
        }
        chooser.showOpenDialog(stage)?.let { loadFile(it) }
    }

    private fun createFileMenu(): MenuBar {
        fun item(label: String, shortcut: String, action: () -> Unit) = MenuItem(label).apply {
            accelerator=KeyCombination.keyCombination(shortcut); setOnAction { action() }
        }
        return MenuBar(Menu("File").apply {
            items.addAll(item("Open Project…","Shortcut+O",::openProject),
                item("Open SVG…","Shortcut+Shift+O",::openSvg),
                MenuItem("SVG Curve Precision…").apply { setOnAction { setSvgCurvePrecision() } },
                recentMenu,SeparatorMenuItem(),
                item("Save Project","Shortcut+S") { saveProject() },
                item("Save Project As…","Shortcut+Shift+S") { saveProject(true) })
        }, Menu("Edit").apply {
            val undo=item("Undo Move","Shortcut+Z") { workArea.undoMove() }.apply { id="undoMove"; isDisable=!workArea.canUndoMove }
            workArea.onUndoAvailabilityChanged={ undo.isDisable=!it }
            items.add(undo)
        })
    }

    private fun setSvgCurvePrecision() {
        val input = TextInputDialog(svgCurveStepMm.toString()).apply {
            initOwner(stage)
            title = "SVG Curve Precision"
            headerText = "Curve sampling step for subsequent SVG imports"
            contentText = "Step, mm (0.01–1)"
        }.showAndWait().orElse(null) ?: return
        val step = input.trim().replace(',', '.').toDoubleOrNull()
        if (step != null && step in 0.01..1.0) svgCurveStepMm = step
        else Alert(Alert.AlertType.ERROR, "SVG curve step must be between 0.01 and 1 mm.").apply {
            initOwner(stage)
        }.showAndWait()
    }

    /** Rebuilds File ▸ Open Recent: numbered entries, folder in the tooltip-like suffix, missing files greyed. */
    internal fun refreshRecentMenu() {
        val files = recentFiles.files
        recentMenu.items.setAll(files.mapIndexed { i, f ->
            val missing = !f.isFile
            val folder = f.absoluteFile.parent ?: ""
            MenuItem("${if (i < 9) "_${i + 1}" else "1_0"}  ${f.name}   —   $folder${if (missing) "  (missing)" else ""}").apply {
                isMnemonicParsing = true
                if (missing) style = "-fx-text-fill: #9e9e9e;"
                setOnAction { openRecent(f) }
            }
        })
        if (files.isEmpty()) recentMenu.items.add(MenuItem("(no recent files)").apply { isDisable = true })
        else recentMenu.items.addAll(SeparatorMenuItem(), MenuItem("Clear Recent").apply {
            id = "clearRecent"; setOnAction { recentFiles.clear(); refreshRecentMenu() }
        })
    }

    private fun openRecent(file: File) {
        if (!file.isFile) {
            val remove = Alert(Alert.AlertType.CONFIRMATION, "${file.path}\nwas not found. Remove it from the recent list?",
                ButtonType.YES, ButtonType.NO).apply { initOwner(stage); headerText = "File not found" }
                .showAndWait().orElse(ButtonType.NO) == ButtonType.YES
            if (remove) { recentFiles.remove(file); refreshRecentMenu() }
            return
        }
        loadFile(file)
    }

    private fun openProject() {
        val chooser=FileChooser().apply {
            title="Open DCNC Project"
            extensionFilters.add(FileChooser.ExtensionFilter("SimpleCAM project (*.dcnc)","*.dcnc"))
            lastDir?.takeIf { it.isDirectory }?.let { initialDirectory=it }
        }
        chooser.showOpenDialog(stage)?.let(::loadFile)
    }

    private fun markProjectChanged() {
        if(!installingProject && workArea.projectDrawing!=null) {
            unsavedChanges=true
            updateProjectTitle()
        }
    }

    private fun updateProjectTitle() {
        stage.title="SimpleCAM 1830 — ${projectFile?.name ?: sourceName.ifBlank { "Untitled" }}${if(unsavedChanges) " *" else ""}"
    }

    internal fun saveProjectTo(file: File) {
        val drawing=requireNotNull(workArea.projectDrawing) { "Open an SVG or project first." }
        ProjectIO.save(file.toPath(),ProjectState(drawing,sourceName,workArea.gridStep,workArea.snapToGrid,workArea.previewVisible,safeZMm))
        projectFile=file; recentFiles.add(file); refreshRecentMenu()
        fileLabel.text=file.name
        unsavedChanges=false; updateProjectTitle()
    }

    private fun saveProject(saveAs: Boolean = false): Boolean {
        if(workArea.projectDrawing==null) {
            Alert(Alert.AlertType.INFORMATION,"Open an SVG or project first.").apply { initOwner(stage); headerText="No project to save" }.showAndWait()
            return false
        }
        try {
            val target=if(!saveAs && projectFile!=null) projectFile!! else {
                val chooser=FileChooser().apply {
                    title="Save DCNC Project"
                    extensionFilters.add(FileChooser.ExtensionFilter("SimpleCAM project (*.dcnc)","*.dcnc"))
                    initialFileName=projectFile?.name ?: (sourceName.substringBeforeLast('.').ifBlank { "project" }+".dcnc")
                    (projectFile?.absoluteFile?.parentFile ?: lastDir)?.takeIf { it.isDirectory }?.let { initialDirectory=it }
                }
                val selected=chooser.showSaveDialog(stage) ?: return false
                val file=if(selected.extension.equals("dcnc",true)) selected else File(selected.parentFile,selected.name+".dcnc")
                if(file!=selected && file.exists()) {
                    val replace=Alert(Alert.AlertType.CONFIRMATION,"Replace ${file.name}?",ButtonType.YES,ButtonType.CANCEL).apply { initOwner(stage) }
                    if(replace.showAndWait().orElse(ButtonType.CANCEL)!=ButtonType.YES) return false
                }
                file
            }
            saveProjectTo(target)
            return true
        } catch(e: Exception) {
            Alert(Alert.AlertType.ERROR,e.message ?: "Cannot save project.").apply { initOwner(stage); headerText="Project was not saved" }.showAndWait()
            return false
        }
    }

    private fun confirmSaveChanges(): Boolean {
        if(!unsavedChanges) return true
        val save=ButtonType("Save"); val discard=ButtonType("Discard")
        val choice=Alert(Alert.AlertType.CONFIRMATION,"Save changes to the current project?",save,discard,ButtonType.CANCEL).apply {
            initOwner(stage); headerText="Unsaved project changes"
        }.showAndWait().orElse(ButtonType.CANCEL)
        return when(choice) { save -> saveProject(); discard -> true; else -> false }
    }

    private fun exportGCode(requestedScope: ExportScope? = null) {
        val scope = requestedScope ?: ChoiceDialog(GCodeExporter.defaultScope(workArea.selected), ExportScope.entries).apply {
            initOwner(stage)
            title = "Export G-code"
            headerText = "Choose export scope"
            contentText = "Scope:"
        }.showAndWait().orElse(null) ?: return
        try {
            // Validate all operations before presenting a destination or touching any file.
            val program = GCodeExporter.generate(workArea.projectContours,workArea.selected,scope,workArea.previewVisible,safeZMm)
            val chooser = FileChooser().apply {
                title = "Save GRBL G-code"
                extensionFilters.add(FileChooser.ExtensionFilter("GRBL G-code (*.nc)","*.nc"))
                initialFileName = (fileLabel.text.substringBeforeLast('.').ifBlank { "simplecam" }) + ".nc"
                lastDir?.takeIf { it.isDirectory }?.let { initialDirectory = it }
            }
            val chosen = chooser.showSaveDialog(stage) ?: return
            val file = if (chosen.extension.equals("nc",true)) chosen else File(chosen.parentFile,chosen.name + ".nc")
            GCodeExporter.writeProgram(file.toPath(),program)
            lastDir = file.absoluteFile.parentFile
            Alert(Alert.AlertType.INFORMATION,"Saved ${file.name}\nZ0 = material top at each cut's start point. Travel height Z+${mm(safeZMm)} — verify it for your setup.").apply {
                initOwner(stage); headerText = "G-code exported"
            }.showAndWait()
        } catch (e: Exception) {
            Alert(Alert.AlertType.ERROR,e.message ?: "Export failed.").apply {
                initOwner(stage); headerText = "Export cancelled — no partial file generated"
            }.showAndWait()
        }
    }

    private fun simulateGCode() {
        val scope=ChoiceDialog(GCodeExporter.defaultScope(workArea.selected),ExportScope.entries).apply {
            initOwner(stage); title="Simulate G-code"; headerText="Choose simulation scope"; contentText="Scope:"
        }.showAndWait().orElse(null) ?: return
        try {
            val program=GCodeExporter.generate(workArea.projectContours,workArea.selected,scope,workArea.previewVisible,safeZMm)
            val pane=GCodeSimulationPane(program)
            Stage().apply {
                initOwner(stage)
                title="G-code simulation — $scope — snapshot"
                scene=Scene(pane,1050.0,740.0)
                minWidth=850.0; minHeight=500.0
                setOnHidden { pane.dispose() }
                show()
            }
        } catch(e: Exception) {
            Alert(Alert.AlertType.ERROR,e.message ?: "Cannot simulate this program.").apply {
                initOwner(stage); headerText="Simulation could not start"
            }.showAndWait()
        }
    }

    private var machineStage: Stage? = null
    private var machinePane: MachineControlPane? = null

    private fun showMachineControl() {
        machineStage?.let { it.show(); it.toFront(); return }
        val pane = MachineControlPane(projectProgram = ::projectProgramForMachine)
        machinePane = pane
        machineStage = Stage().apply {
            initOwner(stage)
            title = "CNC 1830 — Machine control (GRBL, serial)"
            scene = Scene(pane, 1380.0, 840.0)
            minWidth = 1000.0; minHeight = 600.0
            setOnCloseRequest { if (!confirmMachineClose()) it.consume() }
            setOnHidden { pane.dispose(); machineStage = null; machinePane = null }
            show()
        }
    }

    /** Asks before closing the machine window while a program is streaming. */
    private fun confirmMachineClose(): Boolean {
        val pane = machinePane ?: return true
        if (!pane.isStreaming) return true
        return Alert(Alert.AlertType.CONFIRMATION, "A program is being sent to the machine. Closing disconnects the serial port " +
            "and GRBL stops when its buffer runs out.\nClose anyway?", ButtonType.YES, ButtonType.CANCEL).apply {
            initOwner(machineStage ?: stage); headerText = "Program running"
        }.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.YES
    }

    private fun projectProgramForMachine(): Pair<String, String>? {
        val scope = ChoiceDialog(GCodeExporter.defaultScope(workArea.selected), ExportScope.entries).apply {
            initOwner(machineStage ?: stage); title = "Send project to machine"; headerText = "Choose G-code scope"; contentText = "Scope:"
        }.showAndWait().orElse(null) ?: return null
        return try {
            val program = GCodeExporter.generate(workArea.projectContours, workArea.selected, scope, workArea.previewVisible, safeZMm)
            val base = (projectFile?.name ?: sourceName).substringBeforeLast('.').ifBlank { "project" }
            "$base — $scope" to program
        } catch (e: Exception) {
            Alert(Alert.AlertType.ERROR, e.message ?: "Cannot generate G-code.").apply {
                initOwner(machineStage ?: stage); headerText = "G-code could not be generated"
            }.showAndWait()
            null
        }
    }

    internal fun loadFile(file: File) {
        try {
            val isProject=file.extension.equals("dcnc",true)
            var project=if(isProject) ProjectIO.load(file.toPath()) else ProjectState(SvgLoader.load(file, svgCurveStepMm),file.name)
            val hadUnsavedChanges=unsavedChanges
            if(!confirmSaveChanges()) return
            // Saving in the prompt may replace the very file we are opening.
            if(hadUnsavedChanges && isProject && file.canonicalFile==projectFile?.canonicalFile)
                project=ProjectIO.load(file.toPath())
            val d=project.drawing
            installingProject=true
            try {
                workArea.snapToGrid=project.snapToGrid
                workArea.gridStep=project.gridStep
                workArea.previewVisible=project.previewVisible
                safeZMm=project.safeZMm
                workArea.setDrawing(d)
                syncWorkspaceControls()
            } finally { installingProject=false }
            projectFile=if(isProject) file else null
            sourceName=project.sourceName
            unsavedChanges=!isProject
            recentFiles.add(file); refreshRecentMenu()
            updateProjectTitle()
            fileLabel.text = file.name
            sizeLabel.text = d.geometryBounds
                ?.let { "Drawing: ${mm(it.width)} × ${mm(it.height)} mm" }
                ?: "Drawing: (no supported geometry)"
            docLabel.text = if (d.docWidthMm > 0 && d.docHeightMm > 0)
                "Page: ${mm(d.docWidthMm)} × ${mm(d.docHeightMm)} mm" else ""
            val closed = d.contours.count { it.closed }
            countLabel.text = "Contours: ${d.contours.size} (closed $closed, open ${d.contours.size - closed})" +
                (if (d.skipped.isNotEmpty()) "   Skipped: " + d.skipped.entries.joinToString { "${it.value}× <${it.key}>" } else "")
        } catch (e: Exception) {
            Alert(Alert.AlertType.ERROR, "Cannot open ${file.name}:\n${e.message}").apply {
                initOwner(stage)
                headerText = null
            }.showAndWait()
        }
    }

    private fun mm(v: Double) = String.format(Locale.ROOT, "%.2f", v)

    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            launch(SimpleCamApp::class.java, *args)
        }
    }
}
