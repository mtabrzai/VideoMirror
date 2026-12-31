package com.videomirror.core

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/** Answers phones that ask "is there a TV here?". Never mentions the room code. */
class TvBeacon(private val me: Peer, private val tcpPort: () -> Int, private val udpPort: Int = Wire.PORT) {
    private val lock = Any()
    private var stopped = false
    private var socket: DatagramSocket? = null

    fun start() {
        thread(name = "vm-beacon", isDaemon = true) {
            try {
                val s = DatagramSocket(null as java.net.SocketAddress?)
                synchronized(lock) {
                    if (stopped) return@thread s.close()
                    socket = s
                }
                s.reuseAddress = true
                s.bind(InetSocketAddress(udpPort))
                val buffer = ByteArray(512)
                while (!s.isClosed) {
                    val p = DatagramPacket(buffer, buffer.size)
                    s.receive(p)
                    val question = parse(p) ?: continue
                    if (question.type != "find" || question.number("v") != Wire.VERSION.toLong()) continue
                    val answer = Json.write(msg("tv", "v" to Wire.VERSION, "id" to me.id, "name" to me.name, "port" to tcpPort())).toByteArray()
                    try { s.send(DatagramPacket(answer, answer.size, p.socketAddress)) } catch (_: IOException) { }
                }
            } catch (_: IOException) {
                // Finding is a convenience. The code, QR and address still work without it.
            }
        }
    }

    fun stop() = synchronized(lock) {
        stopped = true
        socket?.close() ?: Unit
    }
}

/** Finds TVs on the Wi-Fi. */
object TvFinder {
    private const val ASK_EVERY = 600L

    /**
     * Asks a few times over [forMs] and reports each TV once through [onFound]. Blocks, so call it
     * from a background thread. [prepare] can tie the socket to the Wi-Fi. Stops early once [done] is true.
     */
    fun scan(
        forMs: Long = 3_000,
        udpPort: Int = Wire.PORT,
        prepare: (DatagramSocket) -> Unit = {},
        targets: () -> List<InetAddress> = ::broadcastAddresses,
        done: () -> Boolean = { false },
        onFound: (TvAddress) -> Unit,
    ) {
        val seen = HashSet<String>()
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 100
                try { prepare(s) } catch (_: IOException) { }
                val question = Json.write(msg("find", "v" to Wire.VERSION)).toByteArray()
                val start = monotonicMs()
                var asked = 0
                val buffer = ByteArray(1024)
                while (!done()) {
                    val passed = monotonicMs() - start
                    if (passed >= forMs) return
                    // Broadcasts get lost on busy Wi-Fi, so ask again.
                    if (passed >= asked * ASK_EVERY) {
                        asked++
                        for (t in targets()) try {
                            s.send(DatagramPacket(question, question.size, t, udpPort))
                        } catch (_: IOException) { }
                    }
                    val p = DatagramPacket(buffer, buffer.size)
                    try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                    val tv = read(p) ?: continue
                    if (seen.add(tv.tv!!.id)) onFound(tv)
                }
            }
        } catch (_: IOException) {
        }
    }

    /** Finds one TV that this phone knows, wherever it is now. */
    fun find(
        tvId: String,
        forMs: Long = 2_000,
        udpPort: Int = Wire.PORT,
        prepare: (DatagramSocket) -> Unit = {},
        targets: () -> List<InetAddress> = ::broadcastAddresses,
    ): TvAddress? {
        var found: TvAddress? = null
        scan(forMs, udpPort, prepare, targets, done = { found != null }) { if (it.tv?.id == tvId) found = it }
        return found
    }

    private fun read(p: DatagramPacket): TvAddress? {
        val m = parse(p)?.takeIf { it.type == "tv" && it.number("v") == Wire.VERSION.toLong() } ?: return null
        val id = m.text("id")?.takeIf { it.length in 8..64 && it.all { c -> c.isLetterOrDigit() } } ?: return null
        val port = m.number("port")?.takeIf { it in 1..65535 } ?: return null
        // Use the address that the answer came from, not one that it claims.
        return TvAddress(p.address.hostAddress ?: return null, port.toInt(), Peer(id, Peer.cleanName(m.text("name"), "TV")))
    }

    /** The broadcast address of every network this device is on. */
    fun broadcastAddresses(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        for (ni in LocalAddress.interfaces()) ni.interfaceAddresses.mapNotNullTo(out) { it?.broadcast }
        out.add(InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1)))
        return out.toList()
    }
}

private fun parse(p: DatagramPacket): Msg? = try {
    Json.parseObject(String(p.data, p.offset, p.length, Charsets.UTF_8))
} catch (_: JsonException) {
    null
}

object LocalAddress {
    internal fun interfaces(): List<NetworkInterface> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp && !it.isLoopback }
    } catch (_: IOException) {
        emptyList()
    }

    /** This device's address on the home network, or null when it isn't on one. */
    fun best(): String? = interfaces()
        .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { ni.name to it } }
        .filter { (name, a) -> !a.isLoopbackAddress && !a.isLinkLocalAddress && rank(name) >= 0 }
        .minByOrNull { (name, _) -> rank(name) }?.second?.hostAddress

    /** Wi-Fi and cables first. Mobile data and VPNs never lead to the TV. */
    internal fun rank(name: String): Int = when {
        name.startsWith("wlan") -> 0
        name.startsWith("eth") -> 1
        name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("en") -> 2
        listOf("rmnet", "ccmni", "tun", "tap", "ppp", "ipsec", "dummy", "p2p", "wg").any { name.startsWith(it) } -> -1
        else -> 3
    }

    /** True for addresses that exist only on private networks, which is where TVs are. */
    fun isPrivate(host: String): Boolean {
        val p = host.split('.')
        if (p.size != 4 || p.any { it.isEmpty() || it.length > 3 || !it.all(Char::isDigit) || it.toInt() > 255 }) return false
        val (a, b) = p.map(String::toInt)
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254) || a == 127 || (a == 100 && b in 64..127)
    }
}
