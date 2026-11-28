package org.example.danicnc

import java.util.Locale

/** Where bytes go: the serial port in the app, a recorder in tests. */
fun interface GrblTransport {
    fun write(data: ByteArray)
}

/**
 * GRBL command queue and program streamer using the character-counting protocol
 * (the same approach as grblControl/Candle): lines are sent while they fit in the
 * 127-byte RX buffer, and each `ok`/`error` frees the oldest line.
 *
 * Not thread-safe: call every method from one thread (the JavaFX thread in the app).
 */
class GrblController(private val transport: GrblTransport) {
    enum class Source { USER, PROGRAM, SYSTEM }
    enum class ProgramState { NONE, READY, RUNNING, PAUSED, FINISHED }
    enum class LogKind { SENT, RECEIVED, ERROR, INFO }

    private data class MetricCommand(val text: String, val distanceMode: String? = null, val changesWorkOffset: Boolean = false)

    private class Pending(val text: String, val source: Source, val programIndex: Int = -1,
                          val afterParserState: MetricCommand? = null, val changesWorkOffset: Boolean = false) {
        val size get() = text.length + 1
    }

    private val queue = ArrayDeque<Pending>()
    private val inFlight = ArrayDeque<Pending>()

    var onLog: (String, LogKind) -> Unit = { _, _ -> }
    var onStatus: (GrblStatus) -> Unit = {}
    var onProgramChanged: () -> Unit = {}
    /** A program line answered with `error:` — streaming pauses until the user decides. */
    var onProgramError: (lineIndex: Int, line: String, error: String) -> Unit = { _, _, _ -> }

    /** 25.4 when GRBL reports inches (`$13=1`), else 1.0. */
    var reportScale = 1.0

    var program: List<String> = emptyList(); private set
    var programName = ""; private set
    var programState = ProgramState.NONE; private set
    var programSent = 0; private set
    var programAcked = 0; private set
    var programStartedNanos = 0L; private set
    var programFinishedNanos = 0L; private set

    var lastStatus: GrblStatus? = null; private set
    var grblVersion: String? = null; private set
    var usesLegacyJog = false; private set
    private var parserModes: Set<String>? = null
    private var wco: Axes? = null
    var homeMachinePosition: Axes? = null; private set
    private var awaitingHomePosition = false
    private var resetAfterHold = false

    val bufferUsed: Int get() = inFlight.sumOf { it.size }
    val pendingCommands: Int get() = queue.size + inFlight.size
    val isStreaming: Boolean get() = programState == ProgramState.RUNNING || programState == ProgramState.PAUSED
    val canUseWorkPoint: Boolean get() = !isStreaming && pendingCommands == 0 &&
        lastStatus?.let { it.baseState == "Idle" && it.work != null } == true

    fun loadProgram(name: String, source: String) {
        check(!isStreaming) { "Stop the running program first." }
        program = GrblProtocol.prepareProgram(source)
        programName = name
        programSent = 0; programAcked = 0
        programState = if (program.isEmpty()) ProgramState.NONE else ProgramState.READY
        onProgramChanged()
    }

    /** Queues a G-code line or `$` command; it is sent as soon as buffer space allows. */
    fun command(text: String, source: Source = Source.USER) {
        val t = text.trim()
        if (t.isEmpty()) return
        require(t.length + 1 <= GrblProtocol.RX_BUFFER_SIZE) { "Command is longer than the GRBL buffer." }
        queue.addLast(Pending(t, source))
        pump()
    }

    fun jog(axes: String, feed: String) = jog(axes, feed, "G91")

    /**
     * Absolute jog to work X/Y. With [liftZ], Z first rises to that work height — only when it is
     * currently lower, so a lift never drives the bit down.
     */
    fun jogToWorkPoint(x: String, y: String, feed: String, liftZ: Double? = null) {
        check(canUseWorkPoint) { "Wait for GRBL to be idle and report its work position." }
        val z = checkNotNull(lastStatus?.work).z
        if (liftZ != null && z < liftZ - LIFT_TOLERANCE) jog("Z${fmtMm(liftZ)}", feed, "G90")
        jog("X${x}Y$y", feed, "G90")
        lastStatus = null
    }

    /**
     * Raises Z to work height [liftZ] before a manual XY move; never lowers it.
     * Returns true when the XY move may be queued now (always with `$J` jogging; legacy GRBL 0.9
     * jogging accepts one move at a time, so there the lift goes alone).
     * @throws IllegalStateException when the current work Z is not known yet.
     */
    fun liftBeforeXy(liftZ: Double, feed: String): Boolean {
        val z = checkNotNull(lastStatus?.work?.z) { "Wait for GRBL to report its position before moving XY." }
        if (z >= liftZ - LIFT_TOLERANCE) return true
        jog("Z${fmtMm(liftZ)}", feed, "G90")
        return !usesLegacyJog
    }

    private fun fmtMm(v: Double) = String.format(Locale.ROOT, "%.3f", v)

    /**
     * True after a work zero was set and before the next successful `$H`.
     * Homing redefines the machine coordinates, so a zero set before it no longer
     * points at the same physical place.
     */
    var workZeroSinceHoming = false; private set

    /** Zero XY / Zero Z: `G10 L20 P0` makes the current position work zero for [axes] (e.g. "Z0"). */
    fun setWorkZero(axes: String) {
        queue.addLast(Pending("G10L20P0$axes", Source.USER, changesWorkOffset = true))
        workZeroSinceHoming = true
        pump()
    }

    fun zeroWorkPoint(x: Double, y: Double) {
        check(canUseWorkPoint) { "Wait for GRBL to be idle and report its work position." }
        workZeroSinceHoming = true
        val work = checkNotNull(lastStatus?.work)
        // G10 L20 sets the work coordinates of the current physical position.
        val xy = String.format(Locale.ROOT, "X%.3fY%.3f", work.x - x, work.y - y)
        queueMetricCommand(MetricCommand("G10L20P0$xy", changesWorkOffset = true))
    }

    private fun jog(axes: String, feed: String, distanceMode: String) {
        if (!usesLegacyJog) {
            command("\$J=G21${distanceMode}${axes}F$feed")
            return
        }
        if (isStreaming || lastStatus?.baseState != "Idle" || pendingCommands != 0) return
        queueMetricCommand(MetricCommand("G0$axes", distanceMode))
    }

    private fun queueMetricCommand(command: MetricCommand) {
        queue.addLast(Pending("\$G", Source.SYSTEM, afterParserState = command))
        pump()
    }

    fun resetConnection() {
        clearQueues()
        stopSpindleAfterReset = false
        grblVersion = null
        usesLegacyJog = false
        lastStatus = null
        wco = null
    }

    /** Single-byte real-time command: bypasses the queue and the buffer accounting. */
    fun realtime(b: Byte) {
        transport.write(byteArrayOf(b))
        if (b != GrblProtocol.STATUS_QUERY) onLog(realtimeName(b), LogKind.SENT)
        if (b == GrblProtocol.SOFT_RESET) {
            lastStatus = null
            clearQueues()
        }
    }

    fun startProgram() {
        check(programState == ProgramState.READY || programState == ProgramState.FINISHED) { "No program to send." }
        check(pendingCommands == 0) { "Wait until GRBL has processed the queued commands." }
        programSent = 0; programAcked = 0
        programState = ProgramState.RUNNING
        programStartedNanos = System.nanoTime()
        onLog("Program started: $programName (${program.size} lines)", LogKind.INFO)
        onProgramChanged()
        pump()
    }

    /** Feed hold + stop feeding new lines. */
    fun pauseProgram() {
        if (programState != ProgramState.RUNNING) return
        realtime(GrblProtocol.FEED_HOLD)
        programState = ProgramState.PAUSED
        onProgramChanged()
    }

    fun resumeProgram() {
        if (programState != ProgramState.PAUSED) return
        realtime(GrblProtocol.CYCLE_START)
        programState = ProgramState.RUNNING
        onProgramChanged()
        pump()
    }

    /**
     * Stops the program. While moving, a feed hold is issued first and the soft reset
     * follows once GRBL reports `Hold:0`, so the machine position is not lost.
     */
    fun abort() {
        val moving = lastStatus?.baseState.let { it == "Run" || it == "Jog" || it == "Hold" }
        stopProgram("Program aborted")
        // Feed hold alone keeps the spindle turning; the soft reset is what stops it.
        stopSpindleAfterReset = true
        if (moving && lastStatus?.state != "Hold:0") {
            resetAfterHold = true
            realtime(GrblProtocol.FEED_HOLD)
        } else realtime(GrblProtocol.SOFT_RESET)
    }

    /**
     * Safety fallback for [abort]: if GRBL has not reported `Hold:0` in time, reset now —
     * stopping the spindle matters more than keeping the position.
     */
    fun completeAbort() {
        if (!resetAfterHold) return
        onLog("Hold did not complete in time — resetting to stop the spindle", LogKind.ERROR)
        realtime(GrblProtocol.SOFT_RESET)
    }

    /** True while an abort is waiting for the reset/M5 that stops the spindle. */
    var stopSpindleAfterReset = false; private set

    private fun sendSpindleStop() {
        stopSpindleAfterReset = false
        // Reset already de-energises the spindle; M5/M9 also clears the modal state in case it did not.
        queue.addLast(Pending("M5", Source.SYSTEM))
        queue.addLast(Pending("M9", Source.SYSTEM))
        pump()
    }

    /** Called for every line received from GRBL. */
    fun onLine(raw: String) {
        val line = raw.trim()
        if (line.isEmpty()) return
        GrblProtocol.parseStatus(line, reportScale)?.let {
            if ('|' !in line && (",MPos:" in line || ",WPos:" in line)) usesLegacyJog = true
            handleStatus(it)
            return
        }
        if (inFlight.firstOrNull()?.afterParserState != null && line.startsWith('[') && line.endsWith(']')) {
            val modes = line.removeSurrounding("[", "]").removePrefix("GC:").split(' ').toSet()
            if ("G90" in modes || "G91" in modes) parserModes = modes
        }
        when {
            GrblProtocol.isOk(line) -> acknowledge(null)
            GrblProtocol.isError(line) -> acknowledge(line)
            GrblProtocol.isAlarm(line) -> {
                lastStatus = null
                awaitingHomePosition = false
                parserModes = null
                onLog(GrblProtocol.describe(line), LogKind.ERROR)
                if (isStreaming) stopProgram("Program stopped by alarm")
            }
            GrblProtocol.isWelcome(line) -> {
                grblVersion = line.substringAfter("Grbl ").substringBefore(' ')
                lastStatus = null
                usesLegacyJog = grblVersion?.startsWith("0.") == true
                onLog(line, LogKind.RECEIVED)
                if (isStreaming) stopProgram("Program stopped: GRBL was reset")
                clearQueues()
                if (stopSpindleAfterReset) sendSpindleStop()
            }
            else -> onLog(line, LogKind.RECEIVED)
        }
    }

    /** Forget everything that was in flight (after reset or disconnect). */
    fun clearQueues() {
        queue.clear(); inFlight.clear()
        parserModes = null
        awaitingHomePosition = false
        homeMachinePosition = null
        resetAfterHold = false
        if (isStreaming) stopProgram("Program stopped")
    }

    private fun handleStatus(s: GrblStatus) {
        s.wco?.let { wco = it }
        val offset = wco
        val full = when {
            s.machine != null && s.work == null && offset != null -> s.copy(work = s.machine - offset)
            s.work != null && s.machine == null && offset != null -> s.copy(machine = s.work + offset)
            else -> s
        }
        if (awaitingHomePosition && full.baseState == "Idle" && full.machine != null) {
            homeMachinePosition = full.machine
            awaitingHomePosition = false
        }
        lastStatus = full
        onStatus(full)
        if (resetAfterHold && (full.state == "Hold:0" || full.baseState == "Idle")) {
            resetAfterHold = false
            realtime(GrblProtocol.SOFT_RESET)
        } else if (stopSpindleAfterReset && !resetAfterHold && full.baseState == "Idle" && pendingCommands == 0) {
            // No welcome banner seen after the reset: make sure M5 still goes out.
            sendSpindleStop()
        }
    }

    private fun acknowledge(error: String?) {
        val done = inFlight.removeFirstOrNull()
        if (done == null) {
            if (error != null) onLog(GrblProtocol.describe(error), LogKind.ERROR)
            return
        }
        if (error != null) onLog("${done.text} → ${GrblProtocol.describe(error)}", LogKind.ERROR)
        else if (done.source != Source.PROGRAM) onLog("${done.text} → ok", LogKind.RECEIVED)
        if (done.text.equals("\$H", ignoreCase = true) && error == null) { awaitingHomePosition = true; workZeroSinceHoming = false }
        if (done.changesWorkOffset && error == null) {
            wco = null
            lastStatus = null
            realtime(GrblProtocol.STATUS_QUERY)
        }
        done.afterParserState?.let { command ->
            val modes = parserModes
            parserModes = null
            if (error == null && modes != null && ("G20" in modes || "G21" in modes)) {
                val previousDistance = if ("G90" in modes) "G90" else "G91"
                val restore = (if ("G20" in modes) "G20" else "") +
                    previousDistance.takeIf { command.distanceMode != null && it != command.distanceMode }.orEmpty()
                if (restore.isNotEmpty()) queue.addFirst(Pending(restore, Source.SYSTEM))
                queue.addFirst(Pending("G21${command.distanceMode.orEmpty()}${command.text}", Source.USER,
                    changesWorkOffset = command.changesWorkOffset))
            } else if (error == null) onLog("${command.text} skipped: GRBL did not report the active units and distance mode.", LogKind.ERROR)
        }
        if (done.source == Source.PROGRAM) {
            programAcked++
            if (error != null && programState == ProgramState.RUNNING) {
                programState = ProgramState.PAUSED
                onProgramError(done.programIndex, done.text, GrblProtocol.describe(error))
            }
            if (programAcked == program.size && programSent == program.size) {
                programState = ProgramState.FINISHED
                programFinishedNanos = System.nanoTime()
                onLog("Program finished: $programName", LogKind.INFO)
            }
            onProgramChanged()
        }
        pump()
    }

    private fun stopProgram(message: String) {
        if (!isStreaming) return
        programState = ProgramState.READY
        queue.removeAll { it.source == Source.PROGRAM }
        onLog("$message at line $programAcked of ${program.size}", LogKind.INFO)
        onProgramChanged()
    }

    /** Sends queued commands first, then program lines, while they fit in the RX buffer. */
    private fun pump() {
        if (inFlight.firstOrNull()?.let { it.afterParserState != null || it.changesWorkOffset } == true) return
        var used = bufferUsed
        while (true) {
            val next = queue.firstOrNull()
                ?: if (programState == ProgramState.RUNNING && programSent < program.size)
                    Pending(program[programSent], Source.PROGRAM, programSent) else null
            if (next == null || used + next.size > GrblProtocol.RX_BUFFER_SIZE) break
            if (next.source == Source.PROGRAM && queue.isEmpty()) programSent++ else queue.removeFirst()
            transport.write((next.text + "\n").toByteArray(Charsets.US_ASCII))
            inFlight.addLast(next)
            used += next.size
            if (next.source != Source.PROGRAM) onLog(next.text, LogKind.SENT)
            // Grbl can stop receiving bytes while G10 writes the work offset to EEPROM.
            if (next.afterParserState != null || next.changesWorkOffset) break
        }
    }

    companion object {
        /** Z within this distance below the lift height counts as already lifted, mm. */
        const val LIFT_TOLERANCE = 0.01
    }

    private fun realtimeName(b: Byte) = when (b) {
        GrblProtocol.SOFT_RESET -> "[Ctrl+X] soft reset"
        GrblProtocol.FEED_HOLD -> "[!] feed hold"
        GrblProtocol.CYCLE_START -> "[~] cycle start"
        GrblProtocol.JOG_CANCEL -> "[0x85] jog cancel"
        else -> "[0x%02X]".format(b.toInt() and 0xFF)
    }
}
