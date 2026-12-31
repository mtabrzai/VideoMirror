package com.videomirror.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private val FAST = Timings(
    dial = 1_000, handshake = 1_500, pingEvery = 60, deadAfter = 400, holdSeat = 900, retryFor = 4_000, retrySteps = listOf(40, 80, 120),
)

private fun <T : Any> await(what: String, ms: Long = 6_000, look: () -> T?): T {
    val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
    while (System.nanoTime() < end) {
        look()?.let { return it }
        Thread.sleep(5)
    }
    throw AssertionError("timed out waiting for $what")
}

private fun awaitTrue(what: String, ms: Long = 6_000, look: () -> Boolean) { await(what, ms) { if (look()) true else null } }

private class MemoryPhones : TrustedPhones {
    val map = ConcurrentHashMap<String, ByteArray>()
    override fun token(phoneId: String) = map[phoneId]
    override fun trust(phone: Peer, token: ByteArray) { map[phone.id] = token }
    override fun forgetAll() = map.clear()
}

private class MemoryTvs : KnownTvs {
    val map = ConcurrentHashMap<String, ByteArray>()
    override fun token(tvId: String) = map[tvId]
    override fun remember(tv: Peer, token: ByteArray) { map[tv.id] = token }
}

/** A TV as the app would run it, with everything that it was told. */
private class Tv(val phones: MemoryPhones = MemoryPhones(), port: Int = 0, code: String? = null, id: String = "tv00000000000001", timings: Timings = FAST) : TvServer.Events {
    val seats = CopyOnWriteArrayList<Seat>()
    val codes = CopyOnWriteArrayList<String>()
    val heard = CopyOnWriteArrayList<Msg>()
    val problems = CopyOnWriteArrayList<Throwable>()
    val server = TvServer(Peer(id, "Living room TV"), phones, this, timings)
    val code get() = codes.last()
    val at get() = TvAddress("127.0.0.1", server.port)
    override fun onListening(port: Int) {}
    override fun onCode(code: String) { codes += code }
    override fun onSeat(seat: Seat) { seats += seat }
    override fun onMessage(m: Msg) { heard += m }
    override fun onProblem(t: Throwable) { problems += t }

    init {
        code?.let(server::resumeCode)
        server.start(port)
        awaitTrue("the code") { codes.isNotEmpty() && seats.isNotEmpty() }
    }
}

private class Phone(name: String, val tvs: MemoryTvs = MemoryTvs(), find: (String) -> TvAddress? = { null }, newSocket: () -> Socket = { Socket() }) : PhoneClient.Events {
    val states = CopyOnWriteArrayList<LinkState>()
    val heard = CopyOnWriteArrayList<Msg>()
    val problems = CopyOnWriteArrayList<Throwable>()
    val client = PhoneClient(Peer("phone0000000$name".take(24).filter(Char::isLetterOrDigit), name), tvs, this, FAST, newSocket, find)
    val now get() = states.lastOrNull()
    override fun onLink(state: LinkState) { states += state }
    override fun onMessage(m: Msg) { heard += m }
    override fun onProblem(t: Throwable) { problems += t }

    inline fun <reified S : LinkState> becomes(): S = await("${client.me.name} to be ${S::class.simpleName}, now $now") { now as? S }
}

class PairingTest {
    private val tvs = CopyOnWriteArrayList<Tv>()
    private val phones = CopyOnWriteArrayList<Phone>()
    private fun tv(vararg phones: Unit, make: () -> Tv = { Tv() }) = make().also { tvs += it }
    private fun phone(name: String, make: (String) -> Phone = { Phone(it) }) = make(name).also { phones += it }

    @After fun tidy() {
        phones.forEach { it.client.release() }
        tvs.forEach { it.server.stop() }
        assertEquals("nothing may crash in the background", emptyList<Throwable>(), phones.flatMap { it.problems } + tvs.flatMap { it.problems })
    }

    @Test fun `pairs with the code, then talks both ways`() {
        val tv = tv()
        val ana = phone("Ana")
        ana.client.connect(tv.at, tv.code)
        assertEquals("Living room TV", ana.becomes<LinkState.On>().tv.tv!!.name)
        awaitTrue("the TV to seat Ana") { (tv.seats.last() as? Seat.Taken)?.phone?.name == "Ana" }
        ana.client.send(msg("offer", "sdp" to "x".repeat(20_000)))
        tv.server.send(msg("answer", "sdp" to "hello"))
        assertEquals(20_000, await("offer") { tv.heard.firstOrNull() }.text("sdp")!!.length)
        assertEquals("hello", await("answer") { ana.heard.firstOrNull() }.text("sdp"))
    }

    @Test fun `a paired phone comes back without a code, even after the TV app restarts`() {
        val first = tv()
        val ana = phone("Ana")
        ana.client.connect(first.at, first.code)
        ana.becomes<LinkState.On>()
        ana.client.disconnect()
        awaitTrue("the seat to be free at once") { first.seats.last() == Seat.Empty }
        first.server.stop()
        val second = tv { Tv(first.phones) }
        ana.client.connect(second.at)
        ana.becomes<LinkState.On>()
    }

    @Test fun `a new phone is asked for the code, and a wrong one is refused`() {
        val tv = tv()
        val ana = phone("Ana")
        ana.client.connect(tv.at)
        assertFalse(ana.becomes<LinkState.NeedsCode>().wrong)
        ana.client.connect(tv.at, wrong(tv.code))
        awaitTrue("the wrong code to be refused") { (ana.now as? LinkState.NeedsCode)?.wrong == true }
        assertEquals(listOf<Seat>(Seat.Empty), tv.seats)
        assertTrue(tv.phones.map.isEmpty())
        ana.client.connect(tv.at, tv.code)
        ana.becomes<LinkState.On>()
    }

    private fun wrong(code: String) = if (code == "BBBB") "CCCC" else "BBBB"

    @Test fun `guessing changes the code and makes everyone wait`() {
        val tv = tv()
        val old = tv.code
        val eve = phone("Eve")
        repeat(4) {
            eve.client.connect(tv.at, wrong(tv.code))
            awaitTrue("refusal ${it + 1}") { eve.states.count { s -> (s as? LinkState.NeedsCode)?.wrong == true } == it + 1 }
        }
        eve.client.connect(tv.at, wrong(tv.code))
        val failed = eve.becomes<LinkState.Failed>()
        assertEquals(LinkState.Why.WAIT, failed.why)
        assertTrue(failed.waitSeconds in 1..10)
        awaitTrue("a new code") { tv.codes.size == 2 }
        assertNotEquals(old, tv.code)
        // Even the right code has to wait now.
        val ana = phone("Ana")
        ana.client.connect(tv.at, tv.code)
        assertEquals(LinkState.Why.WAIT, ana.becomes<LinkState.Failed>().why)
    }

    @Test fun `guesses made side by side don't get around the limit`() {
        val tv = tv()
        val tries = List(30) { i -> phone("Bot$i") }
        tries.forEach { it.client.connect(tv.at, wrong(tv.code)) }
        tries.forEach { p -> awaitTrue("an answer") { p.now is LinkState.NeedsCode || p.now is LinkState.Failed } }
        Thread.sleep(100)
        assertEquals("one lockout, so one new code", 2, tv.codes.size)
        assertEquals(listOf<Seat>(Seat.Empty), tv.seats)
    }

    @Test fun `the old code stops working at once, even for a try that has already begun`() {
        val tv = tv()
        val old = tv.code
        Socket("127.0.0.1", tv.server.port).use { s ->
            val io = FrameIo(s.getInputStream(), s.getOutputStream())
            io.writePlain(msg("hello", "v" to 2, "id" to "slow000000000000", "name" to "Slow", "n" to "00".repeat(16)))
            assertEquals("hi", io.readPlain().type)
            val srp = SrpPhone("videomirror", old, SecureRandom())
            io.writePlain(msg("code", "a" to srp.public.toString(16)))
            val reply = io.readPlain()
            val proof = srp.answer(reply.text("s")!!.hexToBytes()!!, java.math.BigInteger(reply.text("b"), 16))!!
            // Five wrong codes from someone else change the code while this try is still going.
            val eve = phone("Eve")
            repeat(5) { i ->
                eve.client.connect(tv.at, wrong(old))
                awaitTrue("answer ${i + 1}") { eve.states.count { it is LinkState.NeedsCode || it is LinkState.Failed } == i + 1 }
            }
            awaitTrue("a new code") { tv.codes.size == 2 }
            io.writePlain(msg("proof", "m" to proof.toHex()))
            assertEquals("no", io.readPlain().type)
        }
        assertEquals(listOf<Seat>(Seat.Empty), tv.seats)
        assertTrue(tv.phones.map.isEmpty())
    }

    @Test fun `a phone that vanishes loses its place, and gets back in by itself`() {
        val tv = tv()
        val proxy = Proxy(tv.server.port)
        val ana = phone("Ana")
        ana.client.connect(TvAddress("127.0.0.1", proxy.port), tv.code)
        ana.becomes<LinkState.On>()
        proxy.freeze() // Like walking out of Wi-Fi range: the sockets stay open, but nothing gets through.
        awaitTrue("the TV to notice") { tv.seats.last() is Seat.Held }
        ana.becomes<LinkState.Lost>()
        proxy.thaw()
        ana.becomes<LinkState.On>()
        awaitTrue("the TV to welcome Ana back") { tv.seats.last() is Seat.Taken }
        proxy.close()
    }

    @Test fun `the place of a phone that never returns is given up`() {
        val tv = tv()
        val proxy = Proxy(tv.server.port)
        val ana = phone("Ana")
        ana.client.connect(TvAddress("127.0.0.1", proxy.port), tv.code)
        ana.becomes<LinkState.On>()
        proxy.close()
        awaitTrue("the TV to hold the seat") { tv.seats.last() is Seat.Held }
        awaitTrue("the TV to give it up") { tv.seats.last() == Seat.Empty }
        assertEquals(LinkState.Why.GONE, ana.becomes<LinkState.Failed>().why)
    }

    @Test fun `another phone can use a held place`() {
        val tv = tv()
        val proxy = Proxy(tv.server.port)
        val ana = phone("Ana")
        val ben = phone("Ben")
        ana.client.connect(TvAddress("127.0.0.1", proxy.port), tv.code)
        ana.becomes<LinkState.On>()
        proxy.close()
        awaitTrue("the TV to hold the seat") { tv.seats.last() is Seat.Held }
        ben.client.connect(tv.at, tv.code)
        ben.becomes<LinkState.On>()
    }

    @Test fun `a second phone is told who is on, and can take over`() {
        val tv = tv()
        val ana = phone("Ana")
        val ben = phone("Ben")
        ana.client.connect(tv.at, tv.code)
        ana.becomes<LinkState.On>()
        ben.client.connect(tv.at, tv.code)
        assertEquals("Ana", ben.becomes<LinkState.Busy>().who)
        assertEquals("Ana", (tv.seats.last() as Seat.Taken).phone.name)
        ben.client.send(msg("offer", "sdp" to "sneaky"))
        ben.client.takeOver()
        ben.becomes<LinkState.On>()
        val out = ana.becomes<LinkState.Failed>()
        assertEquals(LinkState.Why.REPLACED, out.why)
        assertEquals("Ben", out.detail)
        awaitTrue("the TV to show Ben") { (tv.seats.last() as? Seat.Taken)?.phone?.name == "Ben" }
        assertTrue("a waiting phone must not reach the screen", tv.heard.isEmpty())
    }

    @Test fun `a waiting phone gets in when the first one leaves`() {
        val tv = tv()
        val ana = phone("Ana")
        val ben = phone("Ben")
        ana.client.connect(tv.at, tv.code)
        ana.becomes<LinkState.On>()
        ben.client.connect(tv.at, tv.code)
        ben.becomes<LinkState.Busy>()
        ana.client.disconnect()
        ben.becomes<LinkState.On>()
    }

    @Test fun `closing the TV app tells the phone straight away`() {
        val tv = tv()
        val ana = phone("Ana")
        ana.client.connect(tv.at, tv.code)
        ana.becomes<LinkState.On>()
        tv.server.stop()
        assertEquals(LinkState.Why.ENDED, await("the end", 1_000) { ana.now as? LinkState.Failed }.why)
    }

    @Test fun `forgetting phones means they need the new code`() {
        val tv = tv()
        val ana = phone("Ana")
        ana.client.connect(tv.at, tv.code)
        ana.becomes<LinkState.On>()
        val old = tv.code
        tv.server.forgetPhones()
        ana.becomes<LinkState.Failed>()
        awaitTrue("a new code") { tv.code != old }
        ana.client.connect(tv.at)
        assertFalse(ana.becomes<LinkState.NeedsCode>().wrong)
        ana.client.connect(tv.at, tv.code)
        ana.becomes<LinkState.On>()
    }

    @Test fun `finds the TV again after its address changes`() {
        val first = tv()
        val proxy = Proxy(first.server.port)
        val ana = phone("Ana") { Phone(it, find = { id -> if (id == first.server.me.id) first.at else null }) }
        ana.client.connect(TvAddress("127.0.0.1", proxy.port), first.code)
        ana.becomes<LinkState.On>()
        proxy.close()
        ana.becomes<LinkState.Lost>()
        assertEquals(first.at.port, ana.becomes<LinkState.On>().tv.port)
    }

    @Test fun `disconnecting while connecting really stops it`() {
        val tv = tv()
        val ana = phone("Ana")
        repeat(10) {
            ana.client.connect(tv.at, tv.code)
            Thread.sleep(it * 7L)
            ana.client.disconnect()
        }
        ana.becomes<LinkState.Off>()
        Thread.sleep(500)
        assertEquals(LinkState.Off, ana.now)
        awaitTrue("the seat to be free") { tv.seats.last() == Seat.Empty }
    }

    @Test fun `nobody there`() {
        val free = ServerSocket(0).use { it.localPort }
        val ana = phone("Ana")
        ana.client.connect(TvAddress("127.0.0.1", free), "BCDF")
        assertEquals(LinkState.Why.UNREACHABLE, ana.becomes<LinkState.Failed>().why)
    }

    // ---- Strangers on the Wi-Fi ----

    @Test fun `strangers get nothing, whatever they send`() {
        val tv = tv()
        val ana = phone("Ana")
        ana.client.connect(tv.at, tv.code)
        ana.becomes<LinkState.On>()
        awaitTrue("the TV to seat Ana") { tv.seats.last() is Seat.Taken }
        val seats = tv.seats.toList()
        val tries = listOf(
            "GET / HTTP/1.1\r\n\r\n".toByteArray(),
            ByteArray(4) { -1 },
            frame("{\"t\":\"hello\",\"role\":\"display\"}"),
            frame("{\"t\":\"hello\",\"v\":2,\"id\":\"eve0000000000000\",\"name\":\"Eve\",\"n\":\"${"00".repeat(16)}\"}") + frame("{\"t\":\"token\",\"m\":\"${"00".repeat(32)}\"}"),
            frame("{\"t\":\"hello\",\"v\":2,\"id\":\"${ana.client.me.id}\",\"name\":\"Ana\",\"n\":\"${"00".repeat(16)}\"}") + frame("{\"t\":\"token\",\"m\":\"${"00".repeat(32)}\"}"),
            frame("{\"t\":\"hello\",\"v\":2,\"id\":\"eve0000000000000\",\"name\":\"Eve\",\"n\":\"${"00".repeat(16)}\"}") + frame("{\"t\":\"code\",\"a\":\"0\"}") + frame("{\"t\":\"proof\",\"m\":\"${"00".repeat(32)}\"}"),
            frame("[".repeat(3000)),
            ByteArray(100_000) { 0x41 },
        )
        for (bytes in tries) {
            val said = Socket("127.0.0.1", tv.server.port).use { s ->
                s.soTimeout = 3_000
                try { s.getOutputStream().run { write(bytes); flush() } } catch (_: IOException) { }
                try { String(s.getInputStream().readBytes(), Charsets.ISO_8859_1) } catch (_: IOException) { "" }
            }
            assertFalse("the code leaked", said.contains(tv.code))
        }
        Thread.sleep(200)
        assertEquals("Ana must not be bumped off, even for a moment", seats, tv.seats)
        assertEquals(1, ana.states.count { it is LinkState.On })
        assertTrue(ana.now is LinkState.On)
        assertTrue(tv.heard.isEmpty())
    }

    @Test fun `silent and slow strangers are cut off and can't block others`() {
        val tv = tv()
        val idle = List(20) { Socket("127.0.0.1", tv.server.port) }
        val ana = phone("Ana")
        awaitTrue("Ana to get in once the idle ones are dropped", 8_000) {
            if (ana.now !is LinkState.On && ana.now !is LinkState.Connecting) ana.client.connect(tv.at, tv.code)
            ana.now is LinkState.On
        }
        idle.forEach { it.close() }
    }

    @Test fun `a stranger that drips bytes to look busy is cut off too`() {
        val tv = tv()
        Socket("127.0.0.1", tv.server.port).use { s ->
            val start = System.nanoTime()
            s.getOutputStream().write(byteArrayOf(0, 0, 15, -1))
            var cut = false
            s.soTimeout = 50
            while (!cut && System.nanoTime() - start < 5_000_000_000) {
                try {
                    s.getOutputStream().write(32)
                    cut = s.getInputStream().read() < 0
                } catch (_: java.net.SocketTimeoutException) {
                } catch (_: IOException) {
                    cut = true
                }
            }
            assertTrue("never cut off", cut)
        }
    }

    @Test fun `one device can't take up all the places at the door`() {
        val tv = tv()
        val idle = List(30) {
            Socket().apply { bind(java.net.InetSocketAddress("127.0.0.2", 0)); connect(java.net.InetSocketAddress("127.0.0.1", tv.server.port)) }
        }
        val ana = phone("Ana")
        ana.client.connect(tv.at, tv.code)
        await("Ana to get in while the others are still there", 1_200) { ana.now as? LinkState.On }
        idle.forEach { it.close() }
    }

    @Test fun `a TV that is closed while it starts doesn't keep running`() {
        repeat(20) {
            val events = object : TvServer.Events {
                override fun onListening(port: Int) {}
                override fun onCode(code: String) {}
                override fun onSeat(seat: Seat) {}
                override fun onMessage(m: Msg) {}
            }
            val server = TvServer(Peer("tv00000000000001", "TV"), MemoryPhones(), events, FAST)
            val starting = thread { server.start(0) }
            if (it % 2 == 0) Thread.sleep(1)
            server.stop()
            starting.join()
            val port = server.port
            if (port > 0) awaitTrue("port $port to close", 2_000) {
                try { Socket("127.0.0.1", port).close(); false } catch (_: IOException) { true }
            }
        }
    }

    @Test fun `a fake TV can't get a phone to accept it`() {
        val real = tv()
        // Same id and name as the real TV, but it doesn't know the code.
        val fake = tv { Tv(code = if (real.code == "ZZZZ") "XXXX" else "ZZZZ") }
        val ana = phone("Ana")
        ana.client.connect(fake.at, real.code)
        awaitTrue("the fake to be refused") { ana.now is LinkState.NeedsCode || ana.now is LinkState.Failed }
        assertTrue(ana.states.none { it is LinkState.On })
        assertNull(ana.tvs.map[real.server.me.id])
        // And one that skips the check and just says yes.
        val liar = ServerSocket(0)
        thread(isDaemon = true) {
            while (!liar.isClosed) try {
                val s = liar.accept()
                val io = FrameIo(s.getInputStream(), s.getOutputStream())
                io.readPlain()
                io.writePlain(msg("hi", "v" to 2, "id" to real.server.me.id, "name" to "Living room TV", "n" to "00".repeat(16), "known" to true))
                if (io.readPlain().type == "code") {
                    io.writePlain(msg("srp", "s" to "00".repeat(16), "b" to "5"))
                    io.readPlain()
                }
                io.writePlain(msg("ok", "m" to "00".repeat(32)))
            } catch (_: IOException) { }
        }
        ana.client.connect(TvAddress("127.0.0.1", liar.localPort), real.code)
        awaitTrue("the liar to be refused") { (ana.now as? LinkState.Failed)?.why == LinkState.Why.NOT_GENUINE }
        // Also when the phone uses its saved pairing.
        ana.client.connect(real.at, real.code)
        ana.becomes<LinkState.On>()
        ana.client.connect(TvAddress("127.0.0.1", liar.localPort))
        awaitTrue("the liar to be refused again") { (ana.now as? LinkState.Failed)?.why == LinkState.Why.NOT_GENUINE }
        liar.close()
    }

    @Test fun `changing anything on the way breaks the connection`() {
        val tv = tv()
        // Swap the phone's name in transit. Same length, so only the proof can notice.
        val proxy = Proxy(tv.server.port) { bytes -> String(bytes, Charsets.ISO_8859_1).replace("\"Ana\"", "\"Eve\"").toByteArray(Charsets.ISO_8859_1) }
        val ana = phone("Ana")
        ana.client.connect(TvAddress("127.0.0.1", proxy.port), tv.code)
        awaitTrue("the connection to fail") { ana.now is LinkState.Failed }
        assertTrue(ana.states.none { it is LinkState.On })
        assertTrue(tv.heard.isEmpty())
        proxy.close()
    }

    @Test fun `what goes over the air gives nothing away`() {
        val tv = tv()
        val proxy = Proxy(tv.server.port)
        val ana = phone("Ana")
        ana.client.connect(TvAddress("127.0.0.1", proxy.port), tv.code)
        ana.becomes<LinkState.On>()
        ana.client.send(msg("offer", "sdp" to "FINGERPRINT-MARKER"))
        await("offer") { tv.heard.firstOrNull() }
        val air = String(proxy.seen(), Charsets.ISO_8859_1)
        assertTrue("the test must see traffic", air.contains("hello"))
        for (secret in listOf(tv.code, "FINGERPRINT-MARKER", ana.tvs.map.values.single().toHex())) assertFalse(air.contains(secret))
        proxy.close()
    }

    @Test fun `an old app is told to update`() {
        val tv = tv()
        Socket("127.0.0.1", tv.server.port).use { s ->
            val io = FrameIo(s.getInputStream(), s.getOutputStream())
            io.writePlain(msg("hello", "v" to 1, "id" to "old0000000000000", "name" to "Old", "n" to "00".repeat(16)))
            assertEquals("version", io.readPlain().text("why"))
        }
    }

    private fun frame(s: String) = s.toByteArray().let { byteArrayOf(0, 0, (it.size shr 8).toByte(), it.size.toByte()) + it }
}

class FinderTest {
    @Test fun `phones find TVs without learning the code`() {
        val port = java.net.DatagramSocket(0).use { it.localPort }
        val beacon = TvBeacon(Peer("tv00000000000001", "Living room TV"), { 9123 }, port)
        beacon.start()
        try {
            Thread.sleep(150)
            val found = ArrayList<TvAddress>()
            val local = { listOf(InetAddress.getByName("127.0.0.1")) }
            TvFinder.scan(900, port, targets = local) { found += it }
            assertEquals(listOf(TvAddress("127.0.0.1", 9123, Peer("tv00000000000001", "Living room TV"))), found)
            // Junk, and questions from other versions, get no answer.
            java.net.DatagramSocket().use { s ->
                s.soTimeout = 300
                for (q in listOf("VIDEOMIRROR_DISCOVER 1", "{\"t\":\"find\",\"v\":1}", "{", "")) {
                    val b = q.toByteArray()
                    s.send(java.net.DatagramPacket(b, b.size, InetAddress.getByName("127.0.0.1"), port))
                }
                try { s.receive(java.net.DatagramPacket(ByteArray(100), 100)); fail("answered junk") } catch (_: java.net.SocketTimeoutException) { }
            }
        } finally {
            beacon.stop()
        }
    }

    @Test fun `scanning works on whatever networks this machine has`() {
        assertTrue(TvFinder.broadcastAddresses().isNotEmpty())
        val start = System.nanoTime()
        TvFinder.scan(300, java.net.DatagramSocket(0).use { it.localPort }) { fail("found $it") }
        assertTrue((System.nanoTime() - start) / 1_000_000 in 250..2_000)
        assertNotNull(SecureRandom())
    }
}

/** Sits between phone and TV, to freeze, record or change the traffic. */
private class Proxy(private val to: Int, private val change: (ByteArray) -> ByteArray = { it }) {
    private val server = ServerSocket(0)
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val tape = java.io.ByteArrayOutputStream()
    @Volatile private var frozen = false
    val port get() = server.localPort

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) try {
                val a = server.accept()
                val b = Socket("127.0.0.1", to)
                sockets += a; sockets += b
                // Connections made before a freeze stay dead, as they would on real Wi-Fi.
                val doomed = java.util.concurrent.atomic.AtomicBoolean(false)
                pump(a, b, change, doomed)
                pump(b, a, { it }, doomed)
            } catch (_: IOException) { }
        }
    }

    private fun pump(from: Socket, into: Socket, change: (ByteArray) -> ByteArray, doomed: java.util.concurrent.atomic.AtomicBoolean) = thread(isDaemon = true) {
        val buffer = ByteArray(65536)
        try {
            while (true) {
                val n = from.getInputStream().read(buffer)
                if (n < 0) break
                if (frozen) doomed.set(true)
                if (doomed.get()) continue
                val bytes = buffer.copyOf(n)
                synchronized(tape) { tape.write(bytes) }
                into.getOutputStream().run { write(change(bytes)); flush() }
            }
        } catch (_: IOException) { }
        if (!doomed.get()) { from.closeQuietly(); into.closeQuietly() }
    }

    fun freeze() { frozen = true }
    fun thaw() { frozen = false }
    fun seen(): ByteArray = synchronized(tape) { tape.toByteArray() }
    fun close() { server.closeQuietly(); sockets.forEach { it.closeQuietly() } }
}
