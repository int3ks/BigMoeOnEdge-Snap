package com.bigmoe.onedge.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/**
 * Wake-on-LAN for a server model's machine (the PC with llama-server): when the server's host:port does not answer,
 * send magic packets and wait until it does. Packets go to the server's own IP on ports 9 and 7, to the LAN
 * broadcast on 9, and, when set, to an external address (e.g. home.inteks.org:9999 forwarded by the router), so
 * one server entry works at home and away.
 */
object WakeOnLan {
    /** 6 bytes from "AA:BB:CC:DD:EE:FF", "aa-bb-…" or "aabbccddeeff"; null when it is not a MAC address. */
    fun parseMac(text: String): ByteArray? {
        val hex = text.trim().replace(":", "").replace("-", "").replace(".", "")
        if (hex.length != 12 || !hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        return ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /** 6 × 0xFF, then the MAC 16 times. */
    fun magicPacket(mac: ByteArray): ByteArray {
        require(mac.size == 6)
        val out = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) out[i] = 0xFF.toByte()
        for (r in 0 until 16) System.arraycopy(mac, 0, out, 6 + r * 6, 6)
        return out
    }

    /** Host and port of a base URL like http://192.168.1.20:8080/v1 (port from the scheme when missing). */
    fun hostPort(baseUrl: String): Pair<String, Int>? = runCatching {
        val uri = URI(baseUrl.trim())
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
        host to port
    }.getOrNull()

    /** Whether a TCP connection to [host]:[port] opens within [timeoutMs]. */
    fun reachable(host: String, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs); true }
    } catch (_: Exception) {
        false
    }

    /** Sends the magic packet to every target; returns how many sends worked. */
    fun send(server: RemoteServer): Int {
        val mac = parseMac(server.wolMac) ?: return 0
        val packet = magicPacket(mac)
        val targets = ArrayList<Pair<String, Int>>()
        hostPort(server.baseUrl)?.first?.let { host ->
            targets.add(host to 9)
            targets.add(host to 7)
        }
        targets.add("255.255.255.255" to 9)
        if (server.wolHost.isNotBlank()) targets.add(server.wolHost.trim() to (server.wolPort.takeIf { it in 1..65535 } ?: 9))
        var sent = 0
        DatagramSocket().use { socket ->
            socket.broadcast = true
            for ((host, port) in targets) {
                try {
                    socket.send(DatagramPacket(packet, packet.size, InetAddress.getByName(host), port))
                    sent++
                } catch (_: Exception) {
                    // Not resolvable / no route (e.g. the external name while offline): the other targets may work.
                }
            }
        }
        return sent
    }

    /**
     * Wakes [server] if needed: null when it answers (at once or after waking), otherwise the error text.
     * [onStatus] gets a line for the chat while it waits (called in the caller's coroutine, so a flow may emit it).
     * The network calls run on [io]; cancelling the caller ends the wait.
     */
    suspend fun wakeAndWait(
        server: RemoteServer,
        io: CoroutineDispatcher = Dispatchers.IO,
        onStatus: suspend (String) -> Unit = {}
    ): String? {
        if (server.wolMac.isBlank()) return null
        val (host, port) = hostPort(server.baseUrl) ?: return null
        if (withContext(io) { reachable(host, port, QUICK_CHECK_MS) }) return null
        if (parseMac(server.wolMac) == null) return t("Wake-on-LAN: \"{0}\" is not a MAC address.", server.wolMac)
        val started = System.currentTimeMillis()
        val limitMs = server.wolTimeoutS.coerceIn(10, 600) * 1000L
        var lastSend = 0L
        while (true) {
            val now = System.currentTimeMillis()
            if (now - started > limitMs) {
                return t("{0} did not wake up within {1} s ({2}:{3}).", server.name, limitMs / 1000, host, port)
            }
            // Again every few seconds: a packet can get lost, and the first one may go out before the network is up.
            if (now - lastSend >= RESEND_MS) {
                withContext(io) { send(server) }
                lastSend = now
            }
            onStatus(t("Waking {0}… {1} s", server.name, (now - started) / 1000))
            if (withContext(io) { reachable(host, port, POLL_CONNECT_MS) }) return null
            delay(POLL_PAUSE_MS)
        }
    }

    private const val QUICK_CHECK_MS = 1500
    private const val POLL_CONNECT_MS = 1500
    private const val POLL_PAUSE_MS = 1000L
    private const val RESEND_MS = 10_000L
}
