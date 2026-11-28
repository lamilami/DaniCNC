package org.example.danicnc

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GrblControllerTest {
    private val written = mutableListOf<String>()
    private val controller = GrblController { written += String(it, Charsets.US_ASCII) }
    private val sentLines get() = written.filter { it.endsWith("\n") }.map { it.trimEnd('\n') }

    @Test
    fun `move to work point sends absolute XY only and requires an idle work position`() {
        controller.onLine("<Run|WPos:5,6,-2>")
        assertThrows(IllegalStateException::class.java) { controller.jogToWorkPoint("12.5", "-4", "100") }
        controller.onLine("<Idle|WPos:5,6,-2>")
        controller.jogToWorkPoint("12.5", "-4", "100")
        assertEquals(listOf("\$J=G21G90X12.5Y-4F100"), sentLines)
        controller.onLine("ok")
        assertFalse(controller.canUseWorkPoint)
    }

    @Test
    fun `zeroing a work point writes only XY offsets and refreshes work coordinates`() {
        controller.onLine("<Idle|MPos:20,30,8|WCO:10,10,10>")
        controller.zeroWorkPoint(7.0, 25.0)
        assertEquals(listOf("\$G"), sentLines)
        controller.onLine("[GC:G0 G54 G17 G20 G91 G94 M5 M9 T0 F0 S0]")
        controller.onLine("ok")
        assertEquals(listOf("\$G", "G21G10L20P0X3.000Y-5.000"), sentLines)
        controller.onLine("ok")
        assertEquals(listOf("?", "G20\n"), written.takeLast(2))
        controller.onLine("ok")
        controller.onLine("<Idle|MPos:20,30,8>")
        assertFalse(controller.canUseWorkPoint)
        controller.onLine("<Idle|MPos:20,30,8|WCO:17,35,10>")
        assertEquals(Axes(3.0, -5.0, -2.0), controller.lastStatus?.work)
    }

    @Test
    fun `legacy move to work point restores incremental mode and leaves Z unspecified`() {
        controller.onLine("<Idle,WPos:5,6,-2>")
        controller.jogToWorkPoint("12.5", "-4", "100")
        controller.onLine("[G0 G54 G17 G21 G91 G94 M5 M9 T0 F0 S0]")
        controller.onLine("ok")
        assertEquals(listOf("\$G", "G21G90G0X12.5Y-4", "G91"), sentLines)
    }

    @Test
    fun `home is captured from an idle machine position after homing acknowledges`() {
        controller.onLine("<Idle|MPos:-90,-80,-3>")
        assertNull(controller.lastStatus?.work)
        controller.command("\$H")
        controller.onLine("<Home|MPos:-20,-20,-1|WCO:-15,-10,0>")
        assertNull(controller.homeMachinePosition)
        controller.onLine("ok")
        controller.onLine("<Idle|MPos:-1,-1,-1>")
        assertEquals(Axes(-1.0, -1.0, -1.0), controller.homeMachinePosition)
        controller.onLine("<Idle|MPos:-8,-9,-1|WCO:-8,-9,0>")
        assertEquals(Axes(-1.0, -1.0, -1.0), controller.homeMachinePosition)
        controller.resetConnection()
        assertNull(controller.homeMachinePosition)
    }

    @Test
    fun `legacy jog queries parser modes before sending rapid movement and restores them`() {
        controller.onLine("<Idle,MPos:0.000,0.000,0.000>")
        controller.jog("X0.1", "100")
        controller.command("M5")
        assertEquals(listOf("\$G"), sentLines)
        controller.onLine("[G1 G54 G17 G20 G90 G94 M5 M9 T0 F0 S0]")
        controller.onLine("ok")
        assertEquals(listOf("\$G", "G21G91G0X0.1", "G20G90", "M5"), sentLines)
    }

    @Test
    fun `legacy jog requires parser modes and modern jog survives reconnect`() {
        controller.onLine("Grbl 0.9j ['$' for help]")
        controller.onLine("<Idle>")
        controller.jog("Y-1", "100")
        controller.onLine("ok")
        assertEquals(listOf("\$G"), sentLines)

        controller.resetConnection()
        controller.onLine("Grbl 1.1h ['$' for help]")
        controller.jog("Z-0.1", "100")
        assertEquals(listOf("\$G", "\$J=G21G91Z-0.1F100"), sentLines)
    }

    @Test
    fun `parses GRBL 1_1 status with WCO`() {
        val s = GrblProtocol.parseStatus("<Run|MPos:-10.000,-20.500,-3.000|FS:800,12000|WCO:-15.000,-25.000,-5.000|Ov:110,50,100|Bf:15,96>")!!
        assertEquals("Run", s.state)
        assertEquals(Axes(-10.0, -20.5, -3.0), s.machine)
        assertEquals(800.0, s.feed); assertEquals(12000.0, s.spindle)
        assertEquals(listOf(110, 50, 100), s.overrides)
        assertEquals(listOf(15, 96), s.buffer)
    }

    @Test
    fun `parses GRBL 0_9 status and hold substate`() {
        val s = GrblProtocol.parseStatus("<Idle,MPos:1.000,2.000,3.000,WPos:0.500,1.000,1.500>")!!
        assertEquals(Axes(1.0, 2.0, 3.0), s.machine); assertEquals(Axes(0.5, 1.0, 1.5), s.work)
        assertEquals("Hold", GrblProtocol.parseStatus("<Hold:0|MPos:0,0,0|FS:0,0>")!!.baseState)
        assertNull(GrblProtocol.parseStatus("ok"))
    }

    @Test
    fun `work position is derived from the last WCO`() {
        val statuses = mutableListOf<GrblStatus>()
        controller.onStatus = { statuses += it }
        controller.onLine("<Idle|MPos:-10.000,-10.000,-2.000|FS:0,0|WCO:-15.000,-12.000,-5.000>")
        controller.onLine("<Idle|MPos:-5.000,-10.000,-2.000|FS:0,0>")
        assertEquals(Axes(10.0, 2.0, 3.0), statuses.last().work)
    }

    @Test
    fun `inch reports are converted to mm`() {
        controller.reportScale = GrblProtocol.INCH
        var last: GrblStatus? = null
        controller.onStatus = { last = it }
        controller.onLine("<Idle|WPos:1.0000,0.5000,0.0000|FS:10,0>")
        assertEquals(25.4, last!!.work!!.x, 1e-9)
        assertEquals(254.0, last!!.feed!!, 1e-9)
    }

    @Test
    fun `cleans comments and whitespace`() {
        assertEquals("G1X10Y5F800", GrblProtocol.cleanProgramLine("g1 x10 (move) y5 f800 ; cut"))
        assertEquals("", GrblProtocol.cleanProgramLine("%"))
        assertEquals(listOf("G21", "G0Z5"), GrblProtocol.prepareProgram("(header)\nG21\n\n; c\nG0 Z5\n"))
    }

    @Test
    fun `streaming never exceeds the RX buffer and finishes after all oks`() {
        val line = "G1X100.000Y100.000F1000" // 23 chars + newline = 24 bytes
        controller.loadProgram("test", List(20) { line }.joinToString("\n"))
        controller.startProgram()
        assertEquals(5, sentLines.size) // 5 × 24 = 120 ≤ 127, 6 × 24 = 144 > 127
        assertTrue(controller.bufferUsed <= GrblProtocol.RX_BUFFER_SIZE)
        repeat(30) { if (controller.isStreaming) controller.onLine("ok") }
        assertEquals(20, sentLines.size)
        assertEquals(GrblController.ProgramState.FINISHED, controller.programState)
        assertEquals(20, controller.programAcked)
        assertEquals(0, controller.bufferUsed)
    }

    @Test
    fun `program error pauses streaming`() {
        var errorLine = -1
        controller.onProgramError = { i, _, _ -> errorLine = i }
        controller.loadProgram("t", "G0X1\nG0X2\nG0X3")
        controller.startProgram()
        controller.onLine("error:20")
        assertEquals(0, errorLine)
        assertEquals(GrblController.ProgramState.PAUSED, controller.programState)
        controller.resumeProgram()
        controller.onLine("ok"); controller.onLine("ok")
        assertEquals(GrblController.ProgramState.FINISHED, controller.programState)
    }

    @Test
    fun `alarm and reset stop the program`() {
        controller.loadProgram("t", List(50) { "G1X$it" }.joinToString("\n"))
        controller.startProgram()
        controller.onLine("ALARM:1")
        assertEquals(GrblController.ProgramState.READY, controller.programState)
        controller.onLine("Grbl 1.1h ['\$' for help]")
        assertEquals("1.1h", controller.grblVersion)
        assertEquals(0, controller.bufferUsed)
    }

    @Test
    fun `abort while running holds first then resets on Hold 0`() {
        controller.onLine("<Run|MPos:0,0,0|FS:500,0>")
        controller.loadProgram("t", "G1X10F100\nG1X20")
        controller.startProgram()
        written.clear()
        controller.abort()
        assertEquals(listOf("!"), written)
        controller.onLine("<Hold:0|MPos:1,0,0|FS:0,0>")
        assertEquals(listOf("!", "\u0018"), written)
        assertFalse(controller.isStreaming)
        controller.onLine("Grbl 1.1h ['\$' for help]")
        assertEquals(listOf("!", "\u0018", "M5\n", "M9\n"), written)
        assertFalse(controller.stopSpindleAfterReset)
    }

    @Test
    fun `abort resets anyway when the hold never completes`() {
        controller.onLine("<Run|MPos:0,0,0|FS:500,12000>")
        controller.loadProgram("t", "G1X10F100")
        controller.startProgram()
        written.clear()
        controller.abort()
        controller.onLine("<Hold:1|MPos:1,0,0|FS:200,12000>") // still decelerating
        assertEquals(listOf("!"), written)
        controller.completeAbort()
        assertEquals(listOf("!", "\u0018"), written)
    }

    @Test
    fun `abort when idle stops a manually started spindle`() {
        controller.onLine("<Idle|MPos:0,0,0|FS:0,10000>")
        controller.command("M3S10000"); controller.onLine("ok")
        written.clear()
        controller.abort()
        assertEquals(listOf("\u0018"), written)
        controller.onLine("<Idle|MPos:0,0,0|FS:0,0>") // no banner received
        assertEquals(listOf("\u0018", "M5\n", "M9\n"), written)
    }

    @Test
    fun `user commands wait for buffer space`() {
        repeat(10) { controller.command("G0X${"1".repeat(20)}") } // 24 bytes each
        assertEquals(5, sentLines.size)
        controller.onLine("ok")
        assertEquals(6, sentLines.size)
    }

    @Test
    fun `describes error and alarm codes`() {
        assertTrue(GrblProtocol.describe("error:15").contains("Jog target exceeds machine travel"))
        assertTrue(GrblProtocol.describe("ALARM:2").contains("Soft limit"))
    }

    @Test
    fun `machine settings validate`() {
        assertThrows(IllegalArgumentException::class.java) { MachineSettings(spindleMin = 100, spindleMax = 50).validate() }
        assertEquals(listOf("G21G91G38.2Z-30F100", "G0Z1", "G38.2Z-2F10"), MachineSettings().probeCommandList)
    }

    @Test
    fun `XY moves lift to safe Z first but never lower Z`() {
        controller.onLine("Grbl 1.1h ['\$' for help]")
        controller.onLine("<Idle|WPos:10.000,10.000,0.500|FS:0,0|WCO:0,0,0>")
        assertTrue(controller.liftBeforeXy(5.0, "1000"))
        assertEquals(listOf("\$J=G21G90Z5.000F1000"), sentLines)
        written.clear()
        controller.onLine("ok")
        controller.onLine("<Idle|WPos:10.000,10.000,20.000|FS:0,0>")
        assertTrue(controller.liftBeforeXy(5.0, "1000"))
        assertTrue(sentLines.isEmpty(), "Z above safe height must not move down")
    }

    @Test
    fun `move here lifts before travelling and needs a known position`() {
        controller.onLine("Grbl 1.1h ['\$' for help]")
        assertThrows(IllegalStateException::class.java) { controller.liftBeforeXy(5.0, "1000") }
        controller.onLine("<Idle|WPos:0.000,0.000,0.000|FS:0,0|WCO:0,0,0>")
        controller.jogToWorkPoint("30", "20", "800", liftZ = 5.0)
        assertEquals(listOf("\$J=G21G90Z5.000F800", "\$J=G21G90X30Y20F800"), sentLines)
    }

    @Test
    fun `zero before homing is flagged until the next successful home`() {
        controller.setWorkZero("Z0")
        assertEquals(listOf("G10L20P0Z0"), sentLines)
        assertTrue(controller.workZeroSinceHoming)
        controller.onLine("ok")
        controller.command("\$H")
        controller.onLine("ok")
        assertFalse(controller.workZeroSinceHoming)
        controller.setWorkZero("X0Y0")
        assertTrue(controller.workZeroSinceHoming)
    }
}
