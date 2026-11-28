package org.example.danicnc

/** Three machine axes, always in millimetres once they leave [GrblProtocol]. */
data class Axes(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Axes) = Axes(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Axes) = Axes(x - o.x, y - o.y, z - o.z)
    fun scaled(f: Double) = Axes(x * f, y * f, z * f)
}

/** One GRBL real-time status report (`<Idle|MPos:...|FS:...>`), values in mm. */
data class GrblStatus(
    val state: String,
    val machine: Axes? = null,
    val work: Axes? = null,
    val wco: Axes? = null,
    val feed: Double? = null,
    val spindle: Double? = null,
    /** Feed, rapid and spindle overrides, %. */
    val overrides: List<Int>? = null,
    /** Planner blocks free, RX bytes free. */
    val buffer: List<Int>? = null,
    val pins: String? = null,
) {
    /** "Hold:0" → "Hold". */
    val baseState: String get() = state.substringBefore(':')
}

/** GRBL 1.1 wire protocol helpers (with a fallback for 0.9 status reports). */
object GrblProtocol {
    /** GRBL serial RX buffer is 128 bytes; one byte is kept free, as grblControl does. */
    const val RX_BUFFER_SIZE = 127

    const val STATUS_QUERY: Byte = '?'.code.toByte()
    const val CYCLE_START: Byte = '~'.code.toByte()
    const val FEED_HOLD: Byte = '!'.code.toByte()
    const val SOFT_RESET: Byte = 0x18
    const val SAFETY_DOOR: Byte = 0x84.toByte()
    const val JOG_CANCEL: Byte = 0x85.toByte()
    const val FEED_OV_RESET: Byte = 0x90.toByte()
    const val FEED_OV_PLUS_10: Byte = 0x91.toByte()
    const val FEED_OV_MINUS_10: Byte = 0x92.toByte()
    const val FEED_OV_PLUS_1: Byte = 0x93.toByte()
    const val FEED_OV_MINUS_1: Byte = 0x94.toByte()
    const val RAPID_OV_100: Byte = 0x95.toByte()
    const val RAPID_OV_50: Byte = 0x96.toByte()
    const val RAPID_OV_25: Byte = 0x97.toByte()
    const val SPINDLE_OV_RESET: Byte = 0x99.toByte()
    const val SPINDLE_OV_PLUS_10: Byte = 0x9A.toByte()
    const val SPINDLE_OV_MINUS_10: Byte = 0x9B.toByte()
    const val SPINDLE_OV_PLUS_1: Byte = 0x9C.toByte()
    const val SPINDLE_OV_MINUS_1: Byte = 0x9D.toByte()
    const val SPINDLE_STOP_TOGGLE: Byte = 0x9E.toByte()
    const val FLOOD_TOGGLE: Byte = 0xA0.toByte()

    const val INCH = 25.4

    private val axisField = Regex("""(MPos|WPos|WCO):(-?[\d.]+),(-?[\d.]+),(-?[\d.]+)""")

    /**
     * Parses a status report. [scale] converts reported units to mm
     * (1.0 for `$13=0`, 25.4 for `$13=1`). Returns null for any other line.
     */
    fun parseStatus(line: String, scale: Double = 1.0): GrblStatus? {
        val t = line.trim()
        if (t.length < 3 || !t.startsWith("<") || !t.endsWith(">")) return null
        val body = t.substring(1, t.length - 1)
        if ('|' !in body) {
            // GRBL 0.9: <Idle,MPos:0.000,0.000,0.000,WPos:0.000,0.000,0.000>
            val state = body.substringBefore(',')
            var m: Axes? = null; var w: Axes? = null
            for (r in axisField.findAll(body)) {
                val a = axes(r.groupValues.drop(2), scale) ?: continue
                if (r.groupValues[1] == "MPos") m = a else if (r.groupValues[1] == "WPos") w = a
            }
            return GrblStatus(state, m, w, if (m != null && w != null) m - w else null)
        }
        val parts = body.split('|')
        var status = GrblStatus(parts[0])
        for (p in parts.drop(1)) {
            val key = p.substringBefore(':')
            val values = p.substringAfter(':', "").split(',')
            status = when (key) {
                "MPos" -> status.copy(machine = axes(values, scale))
                "WPos" -> status.copy(work = axes(values, scale))
                "WCO" -> status.copy(wco = axes(values, scale))
                "FS" -> status.copy(feed = values.getOrNull(0)?.toDoubleOrNull()?.times(scale),
                    spindle = values.getOrNull(1)?.toDoubleOrNull())
                "F" -> status.copy(feed = values.getOrNull(0)?.toDoubleOrNull()?.times(scale))
                "Ov" -> status.copy(overrides = values.mapNotNull { it.toIntOrNull() }.takeIf { it.size == 3 })
                "Bf" -> status.copy(buffer = values.mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 })
                "Pn" -> status.copy(pins = values.joinToString(","))
                else -> status
            }
        }
        return status
    }

    private fun axes(values: List<String>, scale: Double): Axes? {
        val n = values.take(3).map { it.toDoubleOrNull() ?: return null }
        return if (n.size == 3) Axes(n[0], n[1], n[2]).scaled(scale) else null
    }

    /**
     * Prepares one program line for streaming: removes `( )` and `;` comments,
     * `%` tape markers and whitespace (GRBL ignores it; fewer bytes = fuller buffer).
     * Returns an empty string when nothing remains to send.
     */
    fun cleanProgramLine(raw: String): String {
        val sb = StringBuilder(raw.length)
        var inParen = false
        for (c in raw) {
            when {
                inParen -> if (c == ')') inParen = false
                c == '(' -> inParen = true
                c == ';' -> break
                c == '%' || c.isWhitespace() -> {}
                else -> sb.append(c.uppercaseChar())
            }
        }
        return sb.toString()
    }

    /** Cleans a whole program; throws when a line cannot fit the GRBL RX buffer. */
    fun prepareProgram(source: String): List<String> =
        source.lineSequence().mapIndexedNotNull { i, raw ->
            cleanProgramLine(raw).takeIf { it.isNotEmpty() }?.also {
                require(it.length + 1 <= RX_BUFFER_SIZE) { "Line ${i + 1} is longer than the GRBL buffer (${it.length} chars)." }
            }
        }.toList()

    fun isOk(line: String) = line.trim() == "ok"
    fun isError(line: String) = line.trim().startsWith("error")
    fun isAlarm(line: String) = line.trim().startsWith("ALARM")
    fun isWelcome(line: String) = line.trim().startsWith("Grbl ")

    /** "error:20" → "error:20 — Unsupported or invalid g-code command". */
    fun describe(line: String): String {
        val t = line.trim()
        val code = t.substringAfter(':', "").trim().toIntOrNull() ?: return t
        val text = (if (t.startsWith("ALARM")) ALARMS else ERRORS)[code] ?: return t
        return "$t — $text"
    }

    private val ERRORS = mapOf(
        1 to "G-code words consist of a letter and a value. Letter was not found.",
        2 to "Numeric value format is not valid or missing an expected value.",
        3 to "Grbl '$' system command was not recognized or supported.",
        4 to "Negative value received for an expected positive value.",
        5 to "Homing cycle is not enabled via settings.",
        6 to "Minimum step pulse time must be greater than 3usec.",
        7 to "EEPROM read failed. Reset and restored to default values.",
        8 to "Grbl '$' command cannot be used unless Grbl is IDLE.",
        9 to "G-code locked out during alarm or jog state.",
        10 to "Soft limits cannot be enabled without homing also enabled.",
        11 to "Max characters per line exceeded. Line was not processed.",
        12 to "Grbl '$' setting value exceeds the maximum step rate supported.",
        13 to "Safety door detected as opened and door state initiated.",
        14 to "Build info or startup line exceeded EEPROM line length limit.",
        15 to "Jog target exceeds machine travel. Command ignored.",
        16 to "Jog command with no '=' or contains prohibited g-code.",
        17 to "Laser mode requires PWM output.",
        20 to "Unsupported or invalid g-code command found in block.",
        21 to "More than one g-code command from same modal group found in block.",
        22 to "Feed rate has not yet been set or is undefined.",
        23 to "G-code command in block requires an integer value.",
        24 to "Two G-code commands that both require the use of the XYZ axis words were detected in the block.",
        25 to "A G-code word was repeated in the block.",
        26 to "A G-code command implicitly or explicitly requires XYZ axis words in the block, but none were detected.",
        27 to "N line number value is not within the valid range of 1 - 9,999,999.",
        28 to "A G-code command was sent, but is missing some required P or L value words in the line.",
        29 to "Grbl supports six work coordinate systems G54-G59. G59.1, G59.2, and G59.3 are not supported.",
        30 to "The G53 G-code command requires either a G0 seek or G1 feed motion mode to be active.",
        31 to "There are unused axis words in the block and G80 motion mode cancel is active.",
        32 to "A G2 or G3 arc was commanded but there are no XYZ axis words in the selected plane to trace the arc.",
        33 to "The motion command has an invalid target.",
        34 to "A G2 or G3 arc, traced with the radius definition, had a mathematical error.",
        35 to "A G2 or G3 arc, traced with the offset definition, is missing the IJK offset word.",
        36 to "There are unused, leftover G-code words that aren't used by any command in the block.",
        37 to "The G43.1 dynamic tool length offset command cannot apply an offset to an axis other than its configured axis.",
        38 to "Tool number greater than max supported value.",
    )

    private val ALARMS = mapOf(
        1 to "Hard limit triggered. Position likely lost — re-homing is highly recommended.",
        2 to "Soft limit: G-code motion target exceeds machine travel. Position retained; alarm may be unlocked.",
        3 to "Reset while in motion. Position likely lost — re-homing is highly recommended.",
        4 to "Probe fail. The probe is not in the expected initial state before starting the probe cycle.",
        5 to "Probe fail. Probe did not contact the workpiece within the programmed travel.",
        6 to "Homing fail. Reset during active homing cycle.",
        7 to "Homing fail. Safety door was opened during active homing cycle.",
        8 to "Homing fail. Cycle failed to clear limit switch when pulling off.",
        9 to "Homing fail. Could not find limit switch within search distance.",
    )
}
