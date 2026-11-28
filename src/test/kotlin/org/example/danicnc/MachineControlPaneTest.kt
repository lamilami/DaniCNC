package org.example.danicnc

import javafx.application.Platform
import javafx.embed.swing.SwingFXUtils
import javafx.scene.Scene
import javafx.scene.control.Button
import javafx.scene.control.Label
import javafx.stage.Stage
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class MachineControlPaneTest {
    companion object {
        @JvmStatic @BeforeAll fun startFx() {
            try { Platform.startup {} } catch (_: IllegalStateException) { }
        }
    }

    private fun onFx(block: () -> Unit) {
        var result: Result<Unit>? = null
        val latch = CountDownLatch(1)
        Platform.runLater { result = runCatching(block); latch.countDown() }
        assertTrue(latch.await(20, TimeUnit.SECONDS)); result!!.getOrThrow()
    }

    @Test fun `preview places the platform from the work offset and flags toolpaths outside it`() = onFx {
        val preview = MachinePreview({ true }, {}, {})
        val stage = Stage().apply { scene = Scene(preview, 900.0, 650.0); show() }
        try {
            preview.showPlatform(MachinePreview.Platform(javafx.geometry.Point2D(300.0, 180.0), javafx.geometry.Point2D(0.0, 0.0)))
            assertNull(preview.platformInWork(), "unknown until GRBL reports a position")
            // Work zero 50/40 mm from the platform corner (machine 0,0 = corner).
            preview.showPosition(GrblStatus("Idle", machine = Axes(60.0, 50.0, 0.0), work = Axes(10.0, 10.0, 0.0)), null)
            val (min, max) = preview.platformInWork()!!
            assertEquals(-50.0, min.x, 1e-9); assertEquals(-40.0, min.y, 1e-9)
            assertEquals(250.0, max.x, 1e-9); assertEquals(140.0, max.y, 1e-9)
            val program = "G21 G90 G94\nG0 Z5\nG0 X0 Y0\nG1 Z-1 F200\nG1 X100 Y0 F600\nG1 X100 Y60\nG1 X0 Y60\nG1 X0 Y0\nM2"
            preview.showProgram(runCatching { GCodeSimulation.parse(program, 1500.0) })
            assertEquals(true, preview.toolpathInsidePlatform())
            preview.applyCss(); preview.layout()
            Files.createDirectories(Path.of("target"))
            ImageIO.write(SwingFXUtils.fromFXImage(preview.snapshot(null, null), null), "png", Path.of("target/machine-platform.png").toFile())
            // Machine view: spindle fixed at X 0 on its rail, platform shifted by −work X,
            // Y measured from the platform corner (machine Y 50 → frame Y 50).
            assertTrue(preview.machineFrameActive)
            assertEquals(-10.0, preview.viewShift().x, 1e-9)
            assertEquals(40.0, preview.viewShift().y, 1e-9)
            ImageIO.write(SwingFXUtils.fromFXImage(preview.snapshot(null, null), null), "png", Path.of("target/machine-view-a.png").toFile())
            // Jog X+100: the spindle stays on its rail, the platform slides 100 mm the other way.
            preview.showPosition(GrblStatus("Idle", machine = Axes(160.0, 50.0, 0.0), work = Axes(110.0, 10.0, 0.0)), null)
            assertEquals(-110.0, preview.viewShift().x, 1e-9)
            ImageIO.write(SwingFXUtils.fromFXImage(preview.snapshot(null, null), null), "png", Path.of("target/machine-view-b.png").toFile())
            preview.setMode(MachinePreview.ViewMode.WORK)
            assertFalse(preview.machineFrameActive)
            assertEquals(javafx.geometry.Point2D.ZERO, preview.viewShift())
            preview.setMode(MachinePreview.ViewMode.MACHINE)
            val wide = program.replace("X100", "X280")
            preview.showProgram(runCatching { GCodeSimulation.parse(wide, 1500.0) })
            assertEquals(false, preview.toolpathInsidePlatform())
        } finally { stage.close() }
    }

    @Test fun `machine screen opens disconnected and loads a program`() = onFx {
        val pane = MachineControlPane { "demo" to "G21 G90 G94\nG0 Z5\nG1 X10 F600\nM2" }
        val stage = Stage().apply { scene = Scene(pane, 1380.0, 840.0); show() }
        try {
            pane.applyCss(); pane.layout()
            assertEquals("Connect", (pane.lookup("#machineConnect") as Button).text)
            assertTrue((pane.lookup("#machineLiftZ") as Button).text.startsWith("Safe Z +"))
            assertNotNull(pane.lookup("#machineZeroTest"))
            val switches = pane.lookup("#machineLimitSwitches") as javafx.scene.control.CheckBox
            val home = pane.lookup("#machineHome") as Button
            assertEquals(if (switches.isSelected) "Home (\$H)" else "Home (X0 Y0)", home.text)
            (pane.lookup("#machineFromProject") as Button).fire()
            val send = pane.lookup("#machineSend") as Button
            assertTrue(send.isDisable, "Send needs a connection")
            assertFalse(pane.isStreaming)
            assertTrue((pane.lookup("#machineProgramInfo") as Label).text.contains("estimated"))
            assertEquals("—", (pane.lookup("#machineState") as Label).text)
            Files.createDirectories(Path.of("target"))
            ImageIO.write(SwingFXUtils.fromFXImage(pane.snapshot(null, null), null), "png", Path.of("target/machine-control.png").toFile())
        } finally { stage.close(); pane.dispose() }
    }
}
