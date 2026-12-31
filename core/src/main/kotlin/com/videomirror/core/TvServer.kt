package com.videomirror.core

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/** Phones that have paired before. They can come back without a code. */
interface TrustedPhones {
    fun token(phoneId: String): ByteArray?
    fun trust(phone: Peer, token: ByteArray)
    fun forgetAll()
}

/** Who is connected to the TV. */
sealed class Seat {
    object Empty : Seat()
    data class Taken(val phone: Peer) : Seat()

    /** The phone dropped off without saying goodbye. Its place is kept for a while. */
    data class Held(val phone: Peer) : Seat()
}

/**
 * The TV's side: listens for phones, checks that they know the room code or have paired before, and
 * keeps one of them connected. Nothing is ever handed to a device that hasn't proved itself.
 */
class TvServer(
    val me: Peer,
    private val trusted: TrustedPhones,
    private val events: Events,
    private val timings: Timings = Timings(),
    private val clock: () -> Long = monotonicMs,
    private val random: SecureRandom = SecureRandom(),
) {
    /** All calls come from one background thread. */
    interface Events {
        fun onListening(port: Int)
        fun onCode(code: String)
        fun onSeat(seat: Seat)
        fun onMessage(m: Msg)
        fun onProblem(t: Throwable) {}
    }

    private val loop = Loop("vm-tv").also { it.onCrash = events::onProblem }
    private val guard = CodeGuard(clock)
    private val codeLock = Any()
    private var code = RoomCode.create(random)
    private val handshakes = Semaphore(MAX_HANDSHAKES)

    @Volatile private var listener: ServerSocket? = null
    private var seat: Seat = Seat.Empty
    private var link: Link? = null
    private var hold: ScheduledFuture<*>? = null
    private val waiting = LinkedHashMap<Link, Boolean>()

    val port: Int get() = listener?.localPort ?: 0

    /** Starts listening, on [port] if it's free and otherwise on any other. Blocks briefly, so call it off the main thread. */
    @Throws(IOException::class)
    fun start(port: Int = Wire.PORT) {
        val socket = ServerSocket()
        socket.reuseAddress = true
        try {
            socket.bind(InetSocketAddress(port), 16)
        } catch (e: IOException) {
            socket.bind(InetSocketAddress(0), 16)
        }
        listener = socket
        loop.post {
            events.onListening(socket.localPort)
            events.onCode(synchronized(codeLock) { code })
            events.onSeat(seat)
        }
        thread(name = "vm-accept", isDaemon = true) { accept(socket) }
    }

    private fun accept(socket: ServerSocket) {
        while (!socket.isClosed) {
            val s = try { socket.accept() } catch (e: IOException) {
                if (socket.isClosed) return
                Thread.sleep(200)
                continue
            }
            if (!handshakes.tryAcquire()) {
                s.closeQuietly()
                continue
            }
            thread(name = "vm-hello", isDaemon = true) {
                try { greet(s) } finally { handshakes.release() }
            }
        }
    }

    private val side = object : Handshake.TvSide {
        override fun tokenOf(phoneId: String) = trusted.token(phoneId)
        override fun currentCode() = synchronized(codeLock) { if (guard.waitSeconds() > 0) null else code }
        override fun waitSeconds() = synchronized(codeLock) { guard.waitSeconds() }

        override fun codeTried(code: String, correct: Boolean): Boolean {
            val fresh: String
            synchronized(codeLock) {
                // Tries that ran side by side count one by one, and only against the code still on show.
                if (code != this@TvServer.code || guard.waitSeconds() > 0) return false
                if (correct) {
                    guard.succeeded()
                    return true
                }
                if (!guard.failed()) return false
                fresh = RoomCode.create(random)
                this@TvServer.code = fresh
            }
            loop.post { events.onCode(fresh) }
            return false
        }
    }

    private fun greet(s: Socket) {
        // Slow or silent strangers are cut off, whatever they send.
        val cutOff = loop.after(timings.handshake.toLong()) { s.closeQuietly() }
        try {
            s.tcpNoDelay = true
            s.soTimeout = timings.handshake
            val secured = Handshake(FrameIo(s.getInputStream(), s.getOutputStream()), me, random).asTv(side)
            if (cutOff == null || !cutOff.cancel(false)) return s.closeQuietly()
            val newLink = Link(secured.peer, s, secured.channel, loop, timings, clock)
            loop.post { arrive(newLink, secured.byCode) }
        } catch (e: IOException) {
            s.closeQuietly()
        } catch (e: RuntimeException) {
            s.closeQuietly()
            loop.post { events.onProblem(e) }
        } finally {
            cutOff?.cancel(false)
        }
    }

    private fun arrive(new: Link, byCode: Boolean) {
        if (listener?.isClosed != false) return new.close()
        new.start(
            onMessage = { m ->
                when {
                    new === link && m.type == "bye" -> leave(new, Seat.Empty)
                    new === link -> events.onMessage(m)
                    new in waiting && m.type == "takeover" -> { waiting.remove(new); seatPhone(new) }
                }
            },
            onClosed = {
                waiting.remove(new)
                if (new === link) leave(new, Seat.Held(new.peer))
            },
        )
        if (byCode) {
            val token = ByteArray(32).also(random::nextBytes)
            trusted.trust(new.peer, token)
            new.send(msg("paired", "token" to token.toHex()))
        }
        val holder = link
        if (holder != null && holder.peer.id != new.peer.id) {
            waiting[new] = true
            new.send(msg("busy", "who" to holder.peer.name))
        } else {
            seatPhone(new)
        }
    }

    private fun seatPhone(new: Link) {
        val old = link
        link = new
        hold?.cancel(false)
        if (old != null) old.close(if (old.peer.id == new.peer.id) null else msg("replaced", "by" to new.peer.name))
        new.send(msg("welcome"))
        become(Seat.Taken(new.peer))
    }

    private fun leave(gone: Link, next: Seat) {
        link = null
        gone.close()
        hold?.cancel(false)
        // Someone else is already at the door, so let them in.
        waiting.keys.firstOrNull()?.let { waiting.remove(it); return seatPhone(it) }
        if (next is Seat.Held) hold = loop.after(timings.holdSeat) { if (seat == next) become(Seat.Empty) }
        become(next)
    }

    private fun become(next: Seat) {
        seat = next
        events.onSeat(next)
    }

    /** Sends to the connected phone, if there is one. */
    fun send(m: Msg) = loop.post { link?.send(m) }

    /** Disconnects the phone that's connected or expected back. */
    fun disconnect() = loop.post {
        hold?.cancel(false)
        val old = link
        link = null
        old?.close(msg("bye"))
        if (seat != Seat.Empty) become(Seat.Empty)
    }

    /** Every phone needs the code again, and the code is new. */
    fun forgetPhones() {
        trusted.forgetAll()
        val fresh = RoomCode.create(random)
        synchronized(codeLock) { code = fresh }
        disconnect()
        loop.post { events.onCode(fresh) }
    }

    /** Says goodbye and stops for good. Make a new [TvServer] to start again. */
    fun stop() {
        listener?.closeQuietly()
        loop.post {
            hold?.cancel(false)
            waiting.keys.toList().forEach { it.close() }
            link?.close(msg("bye"))
            link = null
            seat = Seat.Empty
            loop.after(1_200) { loop.shutdown() }
        }
    }

    /** The room code to keep if the server is restarted, so it doesn't change on people mid-typing. */
    fun currentCode(): String = synchronized(codeLock) { code }

    /** Uses [saved] as the room code. Only before [start]. */
    fun resumeCode(saved: String) {
        check(listener == null)
        if (RoomCode.isValid(saved)) synchronized(codeLock) { code = saved }
    }

    private companion object {
        const val MAX_HANDSHAKES = 8
    }
}

internal fun java.io.Closeable.closeQuietly() {
    try { close() } catch (_: IOException) { }
}
