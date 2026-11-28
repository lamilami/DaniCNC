package org.example.danicnc

import com.fazecast.jSerialComm.SerialPort
import java.io.IOException

/**
 * Serial link to a GRBL controller (8N1). A daemon thread reads incoming bytes and
 * reports complete lines through [onLine]; [onClosed] fires once when the link ends
 * (null = closed by us, otherwise the reason it was lost). Both callbacks run on the
 * reader thread.
 */
class SerialGrblPort(
    val portName: String,
    val baud: Int,
    private val onLine: (String) -> Unit,
    private val onClosed: (String?) -> Unit,
) : GrblTransport, AutoCloseable {
    data class PortInfo(val name: String, val description: String) {
        override fun toString() = if (description.isBlank() || description == name) name else "$name — $description"
    }

    private val port: SerialPort = SerialPort.getCommPort(portName)
    @Volatile private var running = false
    private var reader: Thread? = null

    fun open() {
        port.setComPortParameters(baud, 8, SerialPort.ONE_STOP_BIT, SerialPort.NO_PARITY)
        port.setFlowControl(SerialPort.FLOW_CONTROL_DISABLED)
        port.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, 100, 0)
        if (!port.openPort()) throw IOException("Cannot open $portName. Is it used by another program?")
        running = true
        reader = Thread(::readLoop, "grbl-serial-$portName").apply { isDaemon = true; start() }
    }

    override fun write(data: ByteArray) {
        if (!running) throw IOException("$portName is not connected.")
        synchronized(port) {
            if (port.writeBytes(data, data.size) != data.size) throw IOException("Write to $portName failed.")
        }
    }

    override fun close() {
        if (!running) return
        running = false
        port.closePort()
        reader?.takeIf { it !== Thread.currentThread() }?.join(1000)
    }

    private fun readLoop() {
        val buf = ByteArray(512)
        val line = StringBuilder()
        var failure: String? = null
        try {
            while (running) {
                val n = port.readBytes(buf, buf.size)
                if (n < 0) { if (running) failure = "Connection to $portName lost."; break }
                for (i in 0 until n) {
                    when (val c = (buf[i].toInt() and 0xFF).toChar()) {
                        '\n' -> { onLine(line.toString().trimEnd('\r')); line.setLength(0) }
                        else -> if (line.length < 4096) line.append(c)
                    }
                }
            }
        } catch (e: Exception) {
            if (running) failure = e.message ?: "Connection to $portName lost."
        } finally {
            if (running) { running = false; runCatching { port.closePort() } }
            onClosed(failure)
        }
    }

    companion object {
        fun availablePorts(): List<PortInfo> =
            SerialPort.getCommPorts().map { PortInfo(it.systemPortName, it.descriptivePortName ?: "") }
                .sortedWith(compareBy({ it.name.filter(Char::isLetter) }, { it.name.filter(Char::isDigit).toIntOrNull() ?: 0 }))
    }
}
