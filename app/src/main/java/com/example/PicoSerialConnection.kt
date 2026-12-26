package com.example

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Minimal pure-Android-SDK CDC-ACM USB serial driver tailored for Raspberry Pi Pico
 * (RP2040 / RP2350 Arduino-Pico, Mbed OS, Pico SDK stdio_usb) and generic CDC-ACM devices.
 */
class PicoSerialConnection(
    private val usbManager: UsbManager,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnected(deviceName: String, baudRate: Int)
        fun onDisconnected(reason: String?)
        fun onLineReceived(line: String)
        fun onError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val writeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pico-serial-tx").apply { isDaemon = true }
    }

    @Volatile
    private var connection: UsbDeviceConnection? = null
    @Volatile
    private var commInterface: UsbInterface? = null
    @Volatile
    private var dataInterface: UsbInterface? = null
    @Volatile
    private var inEndpoint: UsbEndpoint? = null
    @Volatile
    private var outEndpoint: UsbEndpoint? = null
    @Volatile
    private var controlInterfaceId: Int = 0
    @Volatile
    private var currentDevice: UsbDevice? = null
    private var readerThread: Thread? = null

    val isConnected: Boolean
        get() = running.get() && connection != null

    val connectedDeviceId: Int?
        get() = currentDevice?.deviceId

    fun findCandidateDevices(): List<UsbDevice> {
        val devices = usbManager.deviceList.values.toList()
        return devices
            .filter { selectInterfaces(it) != null }
            .sortedWith(compareByDescending<UsbDevice> { it.vendorId == PICO_VENDOR_ID }.thenBy { it.deviceName })
    }

    fun isSupportedDevice(device: UsbDevice): Boolean =
        device.vendorId == PICO_VENDOR_ID || selectInterfaces(device) != null

    fun connect(device: UsbDevice, baudRate: Int): Boolean {
        disconnect(notify = false)

        val selected = selectInterfaces(device)
        if (selected == null) {
            postError("Device is not a compatible CDC-ACM USB serial port.")
            return false
        }

        val usbConn = usbManager.openDevice(device)
        if (usbConn == null) {
            postError("Failed to open USB device. Check OTG cable and permission.")
            return false
        }

        val commIf = selected.commInterface
        if (commIf != null && commIf.id != selected.dataInterface.id) {
            if (!usbConn.claimInterface(commIf, true)) {
                usbConn.close()
                postError("Could not claim USB control interface.")
                return false
            }
        }

        if (!usbConn.claimInterface(selected.dataInterface, true)) {
            if (commIf != null && commIf.id != selected.dataInterface.id) {
                usbConn.releaseInterface(commIf)
            }
            usbConn.close()
            postError("Could not claim USB data interface.")
            return false
        }

        val ctrlId = commIf?.id ?: selected.dataInterface.id
        if (!sendLineCoding(usbConn, ctrlId, baudRate)) {
            // Non-fatal on some firmware builds that ignore SET_LINE_CODING, log gently only if DTR also fails.
            sendControlLineState(usbConn, ctrlId, dtr = true, rts = true)
        } else {
            // Asserting DTR + RTS is required for Arduino-Pico / Pico SDK `while (!Serial)` loops.
            sendControlLineState(usbConn, ctrlId, dtr = true, rts = true)
        }

        connection = usbConn
        commInterface = commIf
        dataInterface = selected.dataInterface
        inEndpoint = selected.inEndpoint
        outEndpoint = selected.outEndpoint
        controlInterfaceId = ctrlId
        currentDevice = device
        running.set(true)

        val displayName = formatDeviceName(device)
        mainHandler.post { listener.onConnected(displayName, baudRate) }

        startReaderThread(usbConn, selected.inEndpoint)
        return true
    }

    fun setBaudRate(baudRate: Int): Boolean {
        val conn = connection ?: return false
        val ok = sendLineCoding(conn, controlInterfaceId, baudRate)
        if (!ok) {
            postError("Device rejected baud rate change ($baudRate).")
        }
        return ok
    }

    fun send(payload: String) {
        val data = payload.toByteArray(Charsets.UTF_8)
        if (data.isEmpty()) return

        writeExecutor.execute {
            val conn = connection
            val ep = outEndpoint
            if (!running.get() || conn == null || ep == null) {
                postError("Not connected.")
                return@execute
            }

            var offset = 0
            val maxChunk = max(ep.maxPacketSize, 64)
            while (offset < data.size && running.get()) {
                val chunkLen = min(maxChunk, data.size - offset)
                val transferred = conn.bulkTransfer(ep, data, offset, chunkLen, WRITE_TIMEOUT_MS)
                if (transferred < 0) {
                    postError("Failed to send data over USB (error $transferred).")
                    return@execute
                }
                offset += transferred
            }
        }
    }

    fun disconnect(notify: Boolean = true, reason: String? = null) {
        val wasRunning = running.getAndSet(false)
        val conn = connection
        val commIf = commInterface
        val dataIf = dataInterface
        val ctrlId = controlInterfaceId

        connection = null
        commInterface = null
        dataInterface = null
        inEndpoint = null
        outEndpoint = null
        currentDevice = null

        readerThread?.interrupt()
        readerThread = null

        if (conn != null) {
            try {
                // Deassert DTR/RTS cleanly before closing.
                sendControlLineState(conn, ctrlId, dtr = false, rts = false)
            } catch (_: Exception) {
            }
            try {
                if (dataIf != null) conn.releaseInterface(dataIf)
            } catch (_: Exception) {
            }
            try {
                if (commIf != null && commIf.id != dataIf?.id) conn.releaseInterface(commIf)
            } catch (_: Exception) {
            }
            try {
                conn.close()
            } catch (_: Exception) {
            }
        }

        if (notify && wasRunning) {
            mainHandler.post { listener.onDisconnected(reason) }
        }
    }

    fun shutdown() {
        disconnect(notify = false)
        writeExecutor.shutdownNow()
    }

    private fun startReaderThread(conn: UsbDeviceConnection, inEp: UsbEndpoint) {
        val thread = Thread({
            val bufSize = max(inEp.maxPacketSize, 64).coerceAtMost(4096)
            val buffer = ByteArray(bufSize)
            val lineBytes = ByteArrayOutputStream(256)
            var lastByteWasCr = false
            var lastDataAt = 0L
            var rapidErrorCount = 0

            while (running.get()) {
                val startMs = SystemClock.elapsedRealtime()
                val readCount = try {
                    conn.bulkTransfer(inEp, buffer, buffer.size, READ_TIMEOUT_MS)
                } catch (_: Exception) {
                    if (running.get()) {
                        disconnect(notify = true, reason = "USB connection lost")
                    }
                    return@Thread
                }

                val nowMs = SystemClock.elapsedRealtime()
                if (readCount > 0) {
                    rapidErrorCount = 0
                    lastDataAt = nowMs

                    for (i in 0 until readCount) {
                        val b = buffer[i].toInt() and 0xFF
                        when (b) {
                            CR_BYTE -> {
                                emitLine(lineBytes)
                                lastByteWasCr = true
                            }
                            LF_BYTE -> {
                                if (lastByteWasCr) {
                                    lastByteWasCr = false
                                } else {
                                    emitLine(lineBytes)
                                }
                            }
                            else -> {
                                lastByteWasCr = false
                                lineBytes.write(b)
                                // Prevent unbounded growth if firmware streams non-newline text.
                                if (lineBytes.size() >= MAX_PARTIAL_LINE_BYTES) {
                                    emitLine(lineBytes)
                                }
                            }
                        }
                    }
                } else {
                    // Flush partial interactive prompts (no trailing newline) after brief idle.
                    if (lineBytes.size() > 0 && nowMs - lastDataAt >= PARTIAL_FLUSH_IDLE_MS) {
                        emitLine(lineBytes)
                    }

                    // Normal timeout waits ~READ_TIMEOUT_MS. Repeated instant failures imply unplug.
                    if (readCount < 0 && nowMs - startMs < 5L) {
                        rapidErrorCount++
                        if (rapidErrorCount >= MAX_RAPID_ERRORS) {
                            if (running.get()) {
                                disconnect(notify = true, reason = "Device disconnected")
                            }
                            return@Thread
                        }
                        try {
                            Thread.sleep(20L)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                    } else {
                        rapidErrorCount = 0
                    }
                }
            }
        }, "pico-serial-rx").apply { isDaemon = true }

        readerThread = thread
        thread.start()
    }

    private fun emitLine(buffer: ByteArrayOutputStream) {
        val text = buffer.toByteArray().toString(Charsets.UTF_8)
        buffer.reset()
        mainHandler.post { listener.onLineReceived(text) }
    }

    private fun sendLineCoding(conn: UsbDeviceConnection, interfaceId: Int, baudRate: Int): Boolean {
        val coding = byteArrayOf(
            (baudRate and 0xFF).toByte(),
            ((baudRate shr 8) and 0xFF).toByte(),
            ((baudRate shr 16) and 0xFF).toByte(),
            ((baudRate shr 24) and 0xFF).toByte(),
            STOP_BITS_1.toByte(),
            PARITY_NONE.toByte(),
            DATA_BITS_8.toByte(),
        )
        val result = conn.controlTransfer(
            REQTYPE_HOST_TO_INTERFACE_CLASS,
            REQ_SET_LINE_CODING,
            0,
            interfaceId,
            coding,
            coding.size,
            CONTROL_TIMEOUT_MS,
        )
        return result >= 0
    }

    private fun sendControlLineState(
        conn: UsbDeviceConnection,
        interfaceId: Int,
        dtr: Boolean,
        rts: Boolean,
    ): Boolean {
        val value = (if (dtr) 0x01 else 0x00) or (if (rts) 0x02 else 0x00)
        val result = conn.controlTransfer(
            REQTYPE_HOST_TO_INTERFACE_CLASS,
            REQ_SET_CONTROL_LINE_STATE,
            value,
            interfaceId,
            null,
            0,
            CONTROL_TIMEOUT_MS,
        )
        return result >= 0
    }

    private fun postError(message: String) {
        mainHandler.post { listener.onError(message) }
    }

    private data class CdcInterfaces(
        val commInterface: UsbInterface?,
        val dataInterface: UsbInterface,
        val inEndpoint: UsbEndpoint,
        val outEndpoint: UsbEndpoint,
    )

    private fun selectInterfaces(device: UsbDevice): CdcInterfaces? {
        var commIf: UsbInterface? = null
        var dataIf: UsbInterface? = null
        var bulkIn: UsbEndpoint? = null
        var bulkOut: UsbEndpoint? = null

        // First pass: look for standard CDC Communication + CDC Data interface pair.
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM && commIf == null) {
                commIf = iface
            }
            if (iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA && dataIf == null) {
                val pair = findBulkPair(iface)
                if (pair != null) {
                    dataIf = iface
                    bulkIn = pair.first
                    bulkOut = pair.second
                }
            }
        }

        if (dataIf != null && bulkIn != null && bulkOut != null) {
            return CdcInterfaces(commIf, dataIf, bulkIn, bulkOut)
        }

        // Fallback for Raspberry Pi Pico composite firmware exposing bulk pair directly.
        if (device.vendorId == PICO_VENDOR_ID) {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                val pair = findBulkPair(iface)
                if (pair != null) {
                    return CdcInterfaces(commIf, iface, pair.first, pair.second)
                }
            }
        }

        return null
    }

    private fun findBulkPair(iface: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (j in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(j)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) {
                    inEp = ep
                } else if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) {
                    outEp = ep
                }
            }
        }
        return if (inEp != null && outEp != null) inEp to outEp else null
    }

    companion object {
        const val PICO_VENDOR_ID = 0x2E8A // Raspberry Pi (RP2040 / RP2350)

        private const val REQTYPE_HOST_TO_INTERFACE_CLASS =
            UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_CLASS or 0x01 // 0x21
        private const val REQ_SET_LINE_CODING = 0x20
        private const val REQ_SET_CONTROL_LINE_STATE = 0x22

        private const val STOP_BITS_1 = 0
        private const val PARITY_NONE = 0
        private const val DATA_BITS_8 = 8

        private const val READ_TIMEOUT_MS = 100
        private const val WRITE_TIMEOUT_MS = 1000
        private const val CONTROL_TIMEOUT_MS = 500
        private const val PARTIAL_FLUSH_IDLE_MS = 80L
        private const val MAX_PARTIAL_LINE_BYTES = 1024
        private const val MAX_RAPID_ERRORS = 10

        private const val CR_BYTE = 0x0D
        private const val LF_BYTE = 0x0A

        fun formatDeviceName(device: UsbDevice): String {
            val product = device.productName?.trim().orEmpty()
            return when {
                product.isNotEmpty() -> product
                device.vendorId == PICO_VENDOR_ID -> "Raspberry Pi Pico"
                else -> String.format("USB %04X:%04X", device.vendorId, device.productId)
            }
        }
    }
}
