package com.sanjay.usbiphost

import android.hardware.usb.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class UsbIpServer(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val onStatus: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val attached = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var connection: UsbDeviceConnection? = null

    @Volatile
    private var activeClient: Socket? = null

    fun isAttached(): Boolean = attached.get()

    fun start(port: Int = 3240) {
        if (running.getAndSet(true)) return

        thread(name = "USBIP-Session-Host") {
            try {
                val conn = usbManager.openDevice(device)
                if (conn == null) {
                    onStatus("Error: Failed to open USB device")
                    running.set(false)
                    return@thread
                }
                connection = conn

                for (i in 0 until device.interfaceCount) {
                    conn.claimInterface(device.getInterface(i), true)
                }

                val srv = ServerSocket(port)
                serverSocket = srv
                onStatus("Available on port $port (BusID: 1-1) - Ready for PC")

                while (running.get()) {
                    val client = try {
                        srv.accept()
                    } catch (_: Exception) {
                        break
                    }

                    if (attached.get()) {
                        onStatus("Rejected extra client: ${client.inetAddress.hostAddress} (Device already in use)")
                        try { client.close() } catch (_: Exception) {}
                        continue
                    }

                    activeClient = client
                    thread(name = "USBIP-Client") { handleClient(client) }
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Host error: ${e.message}")
            } finally {
                cleanup()
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())

            input.readUnsignedShort()
            val command = input.readUnsignedShort()
            input.readInt()

            when (command) {
                0x8005 -> {
                    sendDeviceList(output)
                    onStatus("Device list sent to ${socket.inetAddress.hostAddress}")
                    socket.close()
                }
                0x8003 -> {
                    val busIdBytes = ByteArray(32)
                    input.readFully(busIdBytes)
                    val busId = String(busIdBytes).trim('\u0000')
                    if (busId == "1-1" && attached.compareAndSet(false, true)) {
                        sendImportReply(output)
                        onStatus("Attached by PC (${socket.inetAddress.hostAddress}) - BusID 1-1")
                        urbLoop(input, output)
                    } else {
                        socket.close()
                    }
                }
                else -> {
                    socket.close()
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                onStatus("PC session ended: ${e.message ?: "Disconnected"}")
            }
        } finally {
            if (attached.getAndSet(false) && running.get()) {
                onStatus("Released - Available again on port 3240 (BusID: 1-1)")
            }
            if (activeClient === socket) {
                activeClient = null
            }
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun writeDeviceDescriptor(buf: ByteBuffer) {
        val path = "/sys/devices/usb1/1-1".toByteArray().copyOf(256)
        val busId = "1-1".toByteArray().copyOf(32)
        buf.put(path)
        buf.put(busId)
        buf.putInt(1)
        buf.putInt(2)
        buf.putInt(2)
        buf.putShort(device.vendorId.toShort())
        buf.putShort(device.productId.toShort())
        buf.putShort(0x0100.toShort())
        buf.put(device.deviceClass.toByte())
        buf.put(device.deviceSubclass.toByte())
        buf.put(device.deviceProtocol.toByte())
        buf.put(1.toByte())
        buf.put(device.configurationCount.toByte())
        buf.put(device.interfaceCount.toByte())
    }

    private fun sendDeviceList(out: DataOutputStream) {
        val ifaceCount = device.interfaceCount
        val totalSize = 12 + 312 + (ifaceCount * 4)
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN)

        buf.putShort(0x0111.toShort())
        buf.putShort(0x0005.toShort())
        buf.putInt(0)
        buf.putInt(1)

        writeDeviceDescriptor(buf)

        for (i in 0 until ifaceCount) {
            val intf = device.getInterface(i)
            buf.put(intf.interfaceClass.toByte())
            buf.put(intf.interfaceSubclass.toByte())
            buf.put(intf.interfaceProtocol.toByte())
            buf.put(0.toByte())
        }

        out.write(buf.array())
        out.flush()
    }

    private fun sendImportReply(out: DataOutputStream) {
        val buf = ByteBuffer.allocate(8 + 312).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(0x0111.toShort())
        buf.putShort(0x0003.toShort())
        buf.putInt(0)
        writeDeviceDescriptor(buf)
        out.write(buf.array())
        out.flush()
    }

    private fun urbLoop(input: DataInputStream, out: DataOutputStream) {
        val conn = connection ?: return
        while (running.get() && attached.get()) {
            val header = ByteArray(48)
            input.readFully(header)
            val hb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)

            val cmd = hb.int
            val seqnum = hb.int
            hb.int
            val direction = hb.int
            val ep = hb.int

            if (cmd == 0x00000002) {
                val ret = ByteBuffer.allocate(48).order(ByteOrder.BIG_ENDIAN)
                ret.putInt(0x00000004)
                ret.putInt(seqnum)
                ret.putInt(0)
                ret.putInt(0)
                ret.putInt(0)
                ret.putInt(0)
                out.write(ret.array())
                out.flush()
                continue
            }

            if (cmd != 0x00000001) continue

            hb.int
            val transferBufferLength = hb.int
            hb.int
            hb.int
            hb.int

            val setup = ByteArray(8)
            hb.get(setup)

            var outData: ByteArray? = null
            if (direction == 0 && transferBufferLength > 0) {
                outData = ByteArray(transferBufferLength)
                input.readFully(outData)
            }

            val payload = if (direction == 1) ByteArray(transferBufferLength) else (outData ?: ByteArray(0))
            var actualLen = 0
            var urbStatus = 0

            if (ep == 0) {
                val requestType = setup[0].toInt() and 0xFF
                val request = setup[1].toInt() and 0xFF
                val value = (setup[2].toInt() and 0xFF) or ((setup[3].toInt() and 0xFF) shl 8)
                val index = (setup[4].toInt() and 0xFF) or ((setup[5].toInt() and 0xFF) shl 8)

                val res = conn.controlTransfer(requestType, request, value, index, payload, transferBufferLength, 2000)
                if (res >= 0) actualLen = res else urbStatus = -32
            } else {
                val endpoint = findEndpoint(ep, direction == 1)
                if (endpoint != null) {
                    val res = conn.bulkTransfer(endpoint, payload, transferBufferLength, 2000)
                    if (res >= 0) actualLen = res else urbStatus = -110
                } else {
                    urbStatus = -22
                }
            }

            val replyHeader = ByteBuffer.allocate(48).order(ByteOrder.BIG_ENDIAN)
            replyHeader.putInt(0x00000003)
            replyHeader.putInt(seqnum)
            replyHeader.putInt(0)
            replyHeader.putInt(0)
            replyHeader.putInt(0)
            replyHeader.putInt(urbStatus)
            replyHeader.putInt(actualLen)
            replyHeader.putInt(0)
            replyHeader.putInt(0)
            replyHeader.putInt(0)

            out.write(replyHeader.array())
            if (direction == 1 && actualLen > 0) {
                out.write(payload, 0, actualLen)
            }
            out.flush()
        }
    }

    private fun findEndpoint(epNum: Int, isIn: Boolean): UsbEndpoint? {
        val targetDir = if (isIn) UsbConstants.USB_DIR_IN else UsbConstants.USB_DIR_OUT
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            for (j in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(j)
                if (ep.endpointNumber == epNum && ep.direction == targetDir) {
                    return ep
                }
            }
        }
        return null
    }

    fun releaseSession() {
        attached.set(false)
        try { activeClient?.close() } catch (_: Exception) {}
        activeClient = null
    }

    fun stop() {
        running.set(false)
        attached.set(false)
        try { activeClient?.close() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        try {
            connection?.let { conn ->
                for (i in 0 until device.interfaceCount) {
                    conn.releaseInterface(device.getInterface(i))
                }
                conn.close()
            }
        } catch (_: Exception) {}
        activeClient = null
        serverSocket = null
        connection = null
        onStatus("Session stopped - Device released")
    }

    private fun cleanup() {
        stop()
    }
}
