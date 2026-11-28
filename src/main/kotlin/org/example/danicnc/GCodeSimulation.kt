package org.example.danicnc

import kotlin.math.*

data class SimPosition(val x: Double, val y: Double, val z: Double) {
    fun interpolate(to: SimPosition, t: Double) = SimPosition(x+(to.x-x)*t,y+(to.y-y)*t,z+(to.z-z)*t)
    fun distance(to: SimPosition) = sqrt((to.x-x)*(to.x-x)+(to.y-y)*(to.y-y)+(to.z-z)*(to.z-z))
}

data class SimMove(val from: SimPosition, val to: SimPosition, val rapid: Boolean,
                   val rateMmMin: Double, val line: Int, val endSeconds: Double, val durationSeconds: Double)
data class SimFrame(val position: SimPosition, val move: SimMove)

/** Reader for absolute millimetre G-code, including XY arcs with incremental centre offsets. */
class GCodeSimulation private constructor(val moves: List<SimMove>, val sourceLines: List<String>) {
    val totalSeconds: Double get() = moves.last().endSeconds

    fun frame(seconds: Double): SimFrame {
        require(seconds.isFinite())
        val time = seconds.coerceIn(0.0,totalSeconds)
        if(time>=totalSeconds) return SimFrame(moves.last().to,moves.last())
        var low=0; var high=moves.lastIndex
        while (low<high) {
            val mid=(low+high)/2
            if (moves[mid].endSeconds<=time) low=mid+1 else high=mid
        }
        val move=moves[low]
        val fraction=((time-(move.endSeconds-move.durationSeconds))/move.durationSeconds).coerceIn(0.0,1.0)
        return SimFrame(move.from.interpolate(move.to,fraction),move)
    }

    companion object {
        // Assumed work origin with Z zeroed on the material top; not a machine position readout.
        val INITIAL_POSITION = SimPosition(0.0,0.0,0.0)
        private val word = Regex("([A-Z])([+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+))")

        fun parse(program: String, rapidMmMin: Double): GCodeSimulation {
            require(rapidMmMin.isFinite() && rapidMmMin>0) { "G0 speed must be positive." }
            val lines=program.lines()
            val moves=mutableListOf<SimMove>()
            var position=INITIAL_POSITION
            var feed: Double?=null
            var motion: Int?=null
            var mm=false; var absolute=false; var perMinute=false; var ended=false
            var time=0.0
            lines.forEachIndexed { index, raw ->
                val line=raw.substringBefore(';').replace(Regex("\\([^()]*\\)"),"").uppercase().trim()
                if (line.isEmpty() || line == "%") return@forEachIndexed
                require(!ended) { "Unexpected command after program end at line ${index+1}" }
                val words=word.findAll(line).toList()
                require(line.replace(word,"").isBlank()) { "Invalid G-code at line ${index+1}" }
                val axes=mutableMapOf<Char,Double>()
                var lineMotion: Int?=null
                for (match in words) {
                    val letter=match.groupValues[1][0]
                    val value=match.groupValues[2].toDouble()
                    require(value.isFinite()) { "Invalid number at line ${index+1}" }
                    when(letter) {
                        'G' -> when(value) {
                            0.0,1.0,2.0,3.0 -> { require(lineMotion==null); lineMotion=value.toInt(); motion=lineMotion }
                            17.0,91.1 -> Unit
                            21.0 -> mm=true
                            90.0 -> absolute=true
                            94.0 -> perMinute=true
                            else -> error("Unsupported G$value at line ${index+1}")
                        }
                        'M' -> { require(value in listOf(2.0,3.0,5.0,30.0)) { "Unsupported M$value" }; if(value==2.0 || value==30.0) ended=true }
                        'S' -> require(value>=0) { "Invalid spindle speed" }
                        'F' -> { require(value>0) { "Invalid feed at line ${index+1}" }; feed=value }
                        'X','Y','Z','I','J','R' -> { require(axes.put(letter,value)==null) { "Duplicate $letter at line ${index+1}" } }
                        else -> error("Unsupported word $letter at line ${index+1}")
                    }
                }
                if (axes.isNotEmpty()) {
                    require(mm && absolute && perMinute && motion!=null) { "Expected G21 G90 G94 and G0–G3 before motion" }
                    val to=SimPosition(axes['X'] ?: position.x,axes['Y'] ?: position.y,axes['Z'] ?: position.z)
                    val rapid=motion==0
                    val rate=if(rapid) rapidMmMin else requireNotNull(feed) { "Missing feed at line ${index+1}" }
                    val arc = if (motion == 2 || motion == 3) xyArc(position, to, axes, motion == 2, index + 1) else null
                    require(arc != null || axes.keys.none { it in "IJR" }) { "Arc parameters require G2 or G3 at line ${index+1}" }
                    val length = arc?.let { hypot(it.radius * abs(it.sweep), to.z - position.z) } ?: position.distance(to)
                    val duration=length/rate*60
                    require(duration.isFinite() && (time+duration).isFinite()) { "Motion time out of range" }
                    if (arc != null) {
                        val pieces = ceil(abs(arc.sweep) / ARC_ANGLE_STEP).toInt()
                        val segmentDuration = duration / pieces
                        var from = position
                        for (piece in 1..pieces) {
                            val fraction = piece.toDouble() / pieces
                            val angle = arc.start + fraction * arc.sweep
                            val end = if (piece == pieces) to else SimPosition(
                                arc.x + arc.radius * cos(angle), arc.y + arc.radius * sin(angle),
                                position.z + fraction * (to.z - position.z))
                            moves.add(SimMove(from, end, false, rate, index + 1, time + fraction * duration, segmentDuration))
                            from = end
                        }
                        time += duration
                    } else if(duration>0) {
                        time+=duration
                        moves.add(SimMove(position,to,rapid,rate,index+1,time,duration))
                    }
                    position=to
                }
            }
            require(moves.isNotEmpty()) { "No movements to simulate." }
            return GCodeSimulation(moves.toList(),lines)
        }

        private const val ARC_ANGLE_STEP = PI / 90.0
        private data class Arc(val x: Double, val y: Double, val radius: Double, val start: Double, val sweep: Double)

        private fun xyArc(from: SimPosition, to: SimPosition, words: Map<Char, Double>, clockwise: Boolean, line: Int): Arc {
            val dx = to.x - from.x
            val dy = to.y - from.y
            val r = words['R']
            val offsetX: Double
            val offsetY: Double
            if (r != null) {
                require('I' !in words && 'J' !in words) { "Use R or I/J at line $line" }
                val halfChord = hypot(dx, dy) / 2
                require(halfChord > 0 && halfChord <= abs(r)) { "Invalid arc radius at line $line" }
                val ratio = halfChord / abs(r)
                val height = abs(r) * sqrt(1 - ratio * ratio)
                val side = if (clockwise == (r > 0)) -1 else 1
                offsetX = dx / 2 - side * (dy / halfChord / 2) * height
                offsetY = dy / 2 + side * (dx / halfChord / 2) * height
            } else {
                require('I' in words || 'J' in words) { "Expected I/J or R for the arc at line $line" }
                offsetX = words['I'] ?: 0.0
                offsetY = words['J'] ?: 0.0
            }
            val radius = hypot(offsetX, offsetY)
            val mismatch = abs(radius - hypot(dx - offsetX, dy - offsetY))
            require(radius.isFinite() && radius > 0 && mismatch <= 0.5 &&
                (mismatch <= 0.005 || mismatch <= radius * 0.001)) { "Arc endpoints have different radii at line $line" }
            val start = atan2(-offsetY, -offsetX)
            val end = atan2(dy - offsetY, dx - offsetX)
            var sweep = (end - start) % (2 * PI)
            if (clockwise && sweep >= 0) sweep -= 2 * PI
            if (!clockwise && sweep <= 0) sweep += 2 * PI
            return Arc(from.x + offsetX, from.y + offsetY, radius, start, sweep)
        }
    }
}

/** Playback uses elapsed monotonic time, so frame rate never changes the feed rate. */
class SimulationPlayback(val program: GCodeSimulation) {
    var seconds=0.0
        private set
    var playing=false
        private set
    var speed=1.0
        set(value) { require(value in listOf(1.0,2.0,4.0,8.0,16.0,32.0,64.0)); field=value }
    fun play() { if(seconds>=program.totalSeconds) seconds=0.0; playing=true }
    fun pause() { playing=false }
    fun reset() { playing=false; seconds=0.0 }
    fun seek(value: Double) {
        require(value.isFinite())
        seconds=value.coerceIn(0.0,program.totalSeconds)
        if(seconds>=program.totalSeconds) playing=false
    }
    fun advance(realSeconds: Double) {
        require(realSeconds.isFinite() && realSeconds>=0)
        if(playing) seek(seconds+realSeconds*speed)
    }
}
