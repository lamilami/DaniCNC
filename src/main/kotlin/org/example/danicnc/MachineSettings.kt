package org.example.danicnc

import java.util.prefs.Preferences

/** Connection and machine settings for the CNC 1830 (GRBL), kept in the user's preferences. */
data class MachineSettings(
    val port: String = "",
    val baud: Int = 115200,
    /** Status report (`?`) polling interval, ms. */
    val queryPeriodMs: Int = 100,
    /**
     * Machine Z (G53) used by "Safe position" and "Restore origin", mm. After homing GRBL
     * puts Z at −pull-off ($27, usually −1), so G53 Z0 would drive back onto the limit switch.
     */
    val safeZ: Double = -2.0,
    /** Safe Z above work Z0 (material top), mm: Home, manual XY moves and the Safe Z button rise to it. */
    val liftZ: Double = 5.0,
    /** Manual XY moves (jog, "move here") first raise Z to [liftZ]. */
    val liftBeforeXy: Boolean = true,
    /** Platform travel area shown in the preview, mm (CNC 1830: X 300 × Y 180 by default). */
    val platformX: Double = 300.0,
    val platformY: Double = 180.0,
    /**
     * Machine position (MPos) of the platform corner with the smallest X and Y. Without homing,
     * machine 0,0 is where the spindle was at power-on, so the default assumes power-on at that corner.
     */
    val platformCornerX: Double = 0.0,
    val platformCornerY: Double = 0.0,
    /** Preview mode: true = machine view (platform moves in X), false = work coordinates ("pro"). */
    val previewMachineView: Boolean = true,
    /**
     * Limit switches fitted and `$22=1`: Home runs the GRBL homing cycle (`$H`).
     * Without them Home returns to work X0 Y0 Z0, lifting Z to [liftZ] for the travel.
     */
    val limitSwitches: Boolean = false,
    /** G0 speed used for the program time estimate, mm/min. */
    val rapidSpeed: Double = 2000.0,
    val spindleMin: Int = 0,
    val spindleMax: Int = 10000,
    /** Commands separated by ';', sent by the Z-probe button. */
    val probeCommands: String = DEFAULT_PROBE,
    /** GRBL `$13`: false = reports in mm, true = reports in inches. */
    val reportInches: Boolean = false,
    val jogStep: Double = 1.0,
    val jogFeed: Double = 1000.0,
    val spindleSpeed: Int = 10000,
) {
    fun validate(): MachineSettings {
        require(baud > 0) { "Baud rate must be positive." }
        require(queryPeriodMs in 20..5000) { "Query period must be 20–5000 ms." }
        require(safeZ.isFinite()) { "Safe Z must be a number." }
        require(liftZ.isFinite() && liftZ > 0 && liftZ <= 100) { "Safe Z above material must be 0–100 mm." }
        require(listOf(platformX, platformY).all { it.isFinite() && it in 10.0..3000.0 }) { "Platform size must be 10–3000 mm." }
        require(platformCornerX.isFinite() && platformCornerY.isFinite()) { "Platform corner must be a number." }
        require(rapidSpeed.isFinite() && rapidSpeed > 0) { "Rapid speed must be positive." }
        require(spindleMin in 0 until spindleMax) { "Spindle min must be ≥ 0 and below max." }
        require(jogStep.isFinite() && jogStep > 0) { "Jog step must be positive." }
        require(jogFeed.isFinite() && jogFeed > 0) { "Jog feed must be positive." }
        return this
    }

    val probeCommandList: List<String> get() = probeCommands.split(';').map { it.trim() }.filter { it.isNotEmpty() }

    companion object {
        const val DEFAULT_PROBE = "G21G91G38.2Z-30F100; G0Z1; G38.2Z-2F10"
        val BAUD_RATES = listOf(9600, 19200, 38400, 57600, 115200, 230400, 250000)

        private val node: Preferences get() = Preferences.userRoot().node("${RecentFiles.PREFS_ROOT}/machine")

        fun load(prefs: Preferences = node): MachineSettings {
            val d = MachineSettings()
            return runCatching {
                MachineSettings(
                    port = prefs.get("port", d.port),
                    baud = prefs.getInt("baud", d.baud),
                    queryPeriodMs = prefs.getInt("queryPeriodMs", d.queryPeriodMs),
                    safeZ = prefs.getDouble("safeZ", d.safeZ),
                    liftZ = prefs.getDouble("liftZ", d.liftZ),
                    limitSwitches = prefs.getBoolean("limitSwitches", d.limitSwitches),
                    liftBeforeXy = prefs.getBoolean("liftBeforeXy", d.liftBeforeXy),
                    platformX = prefs.getDouble("platformX", d.platformX),
                    platformY = prefs.getDouble("platformY", d.platformY),
                    platformCornerX = prefs.getDouble("platformCornerX", d.platformCornerX),
                    platformCornerY = prefs.getDouble("platformCornerY", d.platformCornerY),
                    previewMachineView = prefs.getBoolean("previewMachineView", d.previewMachineView),
                    rapidSpeed = prefs.getDouble("rapidSpeed", d.rapidSpeed),
                    spindleMin = prefs.getInt("spindleMin", d.spindleMin),
                    spindleMax = prefs.getInt("spindleMax", d.spindleMax),
                    probeCommands = prefs.get("probeCommands", d.probeCommands),
                    reportInches = prefs.getBoolean("reportInches", d.reportInches),
                    jogStep = prefs.getDouble("jogStep", d.jogStep),
                    jogFeed = prefs.getDouble("jogFeed", d.jogFeed),
                    spindleSpeed = prefs.getInt("spindleSpeed", d.spindleSpeed),
                ).validate()
            }.getOrDefault(d)
        }

        fun save(s: MachineSettings, prefs: Preferences = node) {
            runCatching {
                prefs.put("port", s.port); prefs.putInt("baud", s.baud)
                prefs.putInt("queryPeriodMs", s.queryPeriodMs); prefs.putDouble("safeZ", s.safeZ); prefs.putDouble("liftZ", s.liftZ); prefs.putBoolean("limitSwitches", s.limitSwitches)
                prefs.putBoolean("liftBeforeXy", s.liftBeforeXy)
                prefs.putDouble("platformX", s.platformX); prefs.putDouble("platformY", s.platformY)
                prefs.putDouble("platformCornerX", s.platformCornerX); prefs.putDouble("platformCornerY", s.platformCornerY)
                prefs.putBoolean("previewMachineView", s.previewMachineView)
                prefs.putDouble("rapidSpeed", s.rapidSpeed)
                prefs.putInt("spindleMin", s.spindleMin); prefs.putInt("spindleMax", s.spindleMax)
                prefs.put("probeCommands", s.probeCommands); prefs.putBoolean("reportInches", s.reportInches)
                prefs.putDouble("jogStep", s.jogStep); prefs.putDouble("jogFeed", s.jogFeed)
                prefs.putInt("spindleSpeed", s.spindleSpeed)
                prefs.flush()
            }
        }
    }
}
