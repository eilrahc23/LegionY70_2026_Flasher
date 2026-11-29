package com.legiony70.flasher

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.InputStream
import java.nio.charset.StandardCharsets

data class FastbootResponse(
    val success: Boolean,
    val status: String,
    val payload: String,
    val infoLines: List<String>
) {
    val fullOutput: String
        get() = buildString {
            infoLines.forEach { append("(bootloader) ").append(it).append("\n") }
            if (payload.isNotBlank()) append(status).append(": ").append(payload)
            else append(status)
        }.trim()
}

class FastbootUsbEngine(private val usbManager: UsbManager) {

    private var device: UsbDevice? = null
    private var usbInterface: UsbInterface? = null
    private var connection: UsbDeviceConnection? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null

    val isConnected: Boolean
        get() = connection != null && epIn != null && epOut != null

    fun findFastbootDevice(): UsbDevice? {
        for (dev in usbManager.deviceList.values) {
            if (findFastbootInterface(dev) != null) {
                return dev
            }
        }
        return null
    }

    private fun findFastbootInterface(dev: UsbDevice): UsbInterface? {
        for (i in 0 until dev.interfaceCount) {
            val intf = dev.getInterface(i)
            // Standard Android Fastboot interface: Class 0xFF, Subclass 0x42, Protocol 0x03
            if (intf.interfaceClass == 0xFF && intf.interfaceSubclass == 0x42 && intf.interfaceProtocol == 0x03) {
                return intf
            }
        }
        return null
    }

    fun open(dev: UsbDevice): Boolean {
        close()
        val intf = findFastbootInterface(dev) ?: return false
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null

        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep
                else if (ep.direction == UsbConstants.USB_DIR_OUT) outEp = ep
            }
        }
        if (inEp == null || outEp == null) return false

        val conn = usbManager.openDevice(dev) ?: return false
        if (!conn.claimInterface(intf, true)) {
            conn.close()
            return false
        }

        device = dev
        usbInterface = intf
        connection = conn
        epIn = inEp
        epOut = outEp
        return true
    }

    fun close() {
        try {
            usbInterface?.let { connection?.releaseInterface(it) }
            connection?.close()
        } catch (_: Exception) {}
        device = null
        usbInterface = null
        connection = null
        epIn = null
        epOut = null
    }

    fun sendCommand(cmd: String, timeoutMs: Int = 30000): FastbootResponse {
        val conn = connection ?: return FastbootResponse(false, "FAIL", "No Fastboot USB connection", emptyList())
        val out = epOut ?: return FastbootResponse(false, "FAIL", "Missing OUT endpoint", emptyList())

        val cmdBytes = cmd.toByteArray(StandardCharsets.US_ASCII)
        val sent = conn.bulkTransfer(out, cmdBytes, cmdBytes.size, timeoutMs)
        if (sent < 0) {
            return FastbootResponse(false, "FAIL", "USB bulkTransfer write failed for: $cmd", emptyList())
        }
        return readResponse(timeoutMs)
    }

    private fun readResponse(timeoutMs: Int): FastbootResponse {
        val conn = connection ?: return FastbootResponse(false, "FAIL", "Disconnected", emptyList())
        val inEp = epIn ?: return FastbootResponse(false, "FAIL", "Missing IN endpoint", emptyList())

        val buf = ByteArray(256)
        val infoLines = mutableListOf<String>()

        while (true) {
            val len = conn.bulkTransfer(inEp, buf, buf.size, timeoutMs)
            if (len < 4) {
                return FastbootResponse(false, "FAIL", "USB read timeout or short packet ($len)", infoLines)
            }
            val packet = String(buf, 0, len, StandardCharsets.US_ASCII)
            val prefix = packet.substring(0, 4)
            val body = if (packet.length > 4) packet.substring(4) else ""

            when (prefix) {
                "INFO" -> infoLines.add(body)
                "OKAY" -> return FastbootResponse(true, "OKAY", body, infoLines)
                "FAIL" -> return FastbootResponse(false, "FAIL", body, infoLines)
                "DATA" -> return FastbootResponse(true, "DATA", body, infoLines)
                else -> return FastbootResponse(false, prefix, body, infoLines)
            }
        }
    }

    fun getvarAll(): FastbootResponse = sendCommand("getvar:all", 15000)

    fun flashStream(
        partition: String,
        inputStream: InputStream,
        fileSize: Long,
        onChunkProgress: ((Long, Long) -> Unit)? = null
    ): FastbootResponse {
        val conn = connection ?: return FastbootResponse(false, "FAIL", "No Fastboot USB connection", emptyList())
        val out = epOut ?: return FastbootResponse(false, "FAIL", "Missing OUT endpoint", emptyList())

        val sizeHex = String.format("%08x", fileSize)
        val dlInit = sendCommand("download:$sizeHex", 30000)
        if (!dlInit.success || dlInit.status != "DATA") {
            return FastbootResponse(false, "FAIL", "download init failed: ${dlInit.fullOutput}", dlInit.infoLines)
        }

        // Android UsbDeviceConnection.bulkTransfer safely handles 16KB buffers across all devices
        val chunkBuf = ByteArray(16384)
        var totalSent = 0L
        while (true) {
            val read = inputStream.read(chunkBuf)
            if (read <= 0) break
            var offset = 0
            while (offset < read) {
                val slice = if (offset == 0 && read == chunkBuf.size) chunkBuf else chunkBuf.copyOfRange(offset, read)
                val written = conn.bulkTransfer(out, slice, slice.size, 30000)
                if (written <= 0) {
                    return FastbootResponse(false, "FAIL", "USB transfer stalled at $totalSent/$fileSize bytes", emptyList())
                }
                offset += written
                totalSent += written
            }
            onChunkProgress?.invoke(totalSent, fileSize)
        }

        val dlDone = readResponse(60000)
        if (!dlDone.success) {
            return FastbootResponse(false, "FAIL", "download finalize failed: ${dlDone.fullOutput}", dlDone.infoLines)
        }

        return sendCommand("flash:$partition", 180000)
    }
}
