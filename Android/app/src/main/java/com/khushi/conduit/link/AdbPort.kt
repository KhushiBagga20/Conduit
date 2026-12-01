package com.khushi.conduit.link

import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel

/**
 * Finds Wireless debugging's port on this phone, so the Mac can reach adb
 * from another network — over Tailscale — where Bonjour cannot tell it.
 *
 * Android gives apps no way to ask: the port is chosen anew whenever
 * Wireless debugging starts, the property that once held it is empty on
 * Android 16, and apps may not read the socket tables. So this knocks on
 * the phone's own ports, over loopback, and asks each that answers to start
 * an adb session. Only adbd's Wireless debugging port replies "STLS" — let's
 * switch to TLS — and that reply is the whole check: nothing more is sent,
 * and the connection is closed. It never leaves the phone.
 */
object AdbPort {

    private const val A_CNXN = 0x4e584e43
    private const val A_STLS = 0x534c5453

    @Volatile private var lastFound: Int? = null

    /**
     * The port, or null when Wireless debugging is not listening. The last
     * one found is tried first; otherwise the search stops at the first port
     * that answers as adbd — MEASURED, a search that finds nothing takes
     * about 25 seconds, so it is worth stopping early.
     */
    fun find(): Int? {
        lastFound?.takeIf(::isWirelessDebugging)?.let { return it }
        val found = firstOpenPort(ephemeralRange(), ::isWirelessDebugging)
        lastFound = found
        return found
    }

    /** Wireless debugging binds a port the kernel picks: from the ephemeral range. */
    private fun ephemeralRange(): IntRange = runCatching {
        val (low, high) = File("/proc/sys/net/ipv4/ip_local_port_range").readText().trim().split(Regex("\\s+")).map(String::toInt)
        low..high
    }.getOrDefault(32768..60999)

    /** The first port that accepts a connection on loopback and passes [check], a batch at a time. */
    private fun firstOpenPort(range: IntRange, check: (Int) -> Boolean): Int? {
        val loopback = InetAddress.getLoopbackAddress()
        Selector.open().use { selector ->
            for (batch in range.chunked(1024)) {
                val open = mutableListOf<Int>()
                val pending = mutableMapOf<SocketChannel, Int>()
                for (port in batch) {
                    val channel = SocketChannel.open()
                    channel.configureBlocking(false)
                    try {
                        if (channel.connect(InetSocketAddress(loopback, port))) {
                            open += port
                            channel.close()
                        } else {
                            channel.register(selector, SelectionKey.OP_CONNECT)
                            pending[channel] = port
                        }
                    } catch (_: Exception) {
                        channel.close()
                    }
                }
                // Loopback answers at once, refused or accepted.
                val deadline = System.currentTimeMillis() + 300
                while (pending.isNotEmpty() && System.currentTimeMillis() < deadline) {
                    if (selector.select(50) == 0) continue
                    val ready = selector.selectedKeys().toList()
                    selector.selectedKeys().clear()
                    for (key in ready) {
                        val channel = key.channel() as SocketChannel
                        val port = pending.remove(channel) ?: continue
                        if (runCatching { channel.finishConnect() }.getOrDefault(false)) open += port
                        key.cancel()
                        channel.close()
                    }
                }
                for (channel in pending.keys) runCatching { channel.close() }
                selector.selectNow()
                open.sorted().firstOrNull(check)?.let { return it }
            }
        }
        return null
    }

    /** Asks for an adb session and listens for adbd's "switch to TLS". */
    private fun isWirelessDebugging(port: Int): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 300)
            socket.soTimeout = 500
            val payload = "host::\u0000".toByteArray()
            val message = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(A_CNXN).putInt(0x01000001).putInt(256 * 1024).putInt(payload.size)
                .putInt(payload.sumOf { it.toInt() and 0xFF }).putInt(A_CNXN.inv())
                .put(payload)
                .array()
            socket.getOutputStream().apply { write(message); flush() }
            val reply = ByteArray(24)
            var read = 0
            val input = socket.getInputStream()
            while (read < reply.size) {
                val count = input.read(reply, read, reply.size - read)
                if (count < 0) break
                read += count
            }
            read == reply.size && ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN).int == A_STLS
        }
    }.getOrDefault(false)
}
