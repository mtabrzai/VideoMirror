package com.videomirror.core

import java.io.IOException
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * One thread that owns all the state of a [TvServer] or [PhoneClient]. Callers and sockets only post
 * work to it, so there are no locks to get in a knot, and nothing here ever touches the network on
 * an app's main thread.
 */
internal class Loop(name: String) {
    private val pool = ScheduledThreadPoolExecutor(1) { r -> Thread(r, name).apply { isDaemon = true } }.apply {
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }

    /** Set to see problems that would otherwise be swallowed. */
    var onCrash: (Throwable) -> Unit = {}

    private fun guarded(work: () -> Unit) = Runnable { try { work() } catch (t: Throwable) { onCrash(t) } }

    fun post(work: () -> Unit) {
        try { pool.execute(guarded(work)) } catch (_: RejectedExecutionException) { }
    }

    fun after(ms: Long, work: () -> Unit): ScheduledFuture<*>? =
        try { pool.schedule(guarded(work), ms, TimeUnit.MILLISECONDS) } catch (_: RejectedExecutionException) { null }

    fun every(ms: Long, work: () -> Unit): ScheduledFuture<*>? =
        try { pool.scheduleWithFixedDelay(guarded(work), ms, ms, TimeUnit.MILLISECONDS) } catch (_: RejectedExecutionException) { null }

    fun shutdown() = pool.shutdown()
}

internal val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000 }

/** A proven, encrypted connection to the other side. Everything except [send] and [close] runs on [loop]. */
internal class Link(
    val peer: Peer,
    private val socket: Socket,
    private val channel: SealedChannel,
    private val loop: Loop,
    private val timings: Timings,
    private val clock: () -> Long,
) {
    private val outbox = LinkedBlockingQueue<Msg>(OUTBOX)
    @Volatile private var lastHeard = clock()
    @Volatile private var ending = false
    private var closed = false
    private var started = false
    private var pinger: ScheduledFuture<*>? = null

    fun start(onMessage: (Msg) -> Unit, onClosed: () -> Unit) {
        started = true
        socket.soTimeout = 0
        val finish = {
            if (!closed) {
                closed = true
                pinger?.cancel(false)
                shut()
                onClosed()
            }
        }
        thread(name = "vm-write", isDaemon = true) {
            try {
                while (true) {
                    val m = outbox.take()
                    if (m === END) break
                    channel.send(m)
                }
            } catch (_: IOException) {
            } catch (_: InterruptedException) {
            }
            shut()
        }
        thread(name = "vm-read", isDaemon = true) {
            try {
                while (true) {
                    val m = channel.receive()
                    lastHeard = clock()
                    if (m.type != "ping") loop.post { if (!closed) onMessage(m) }
                }
            } catch (_: IOException) {
            }
            loop.post(finish)
        }
        pinger = loop.every(timings.pingEvery) {
            if (clock() - lastHeard > timings.deadAfter) finish() else send(PING)
        }
    }

    /** Never blocks. A link too slow to take small control messages is treated as dead. */
    fun send(m: Msg) {
        if (!ending && !outbox.offer(m)) shut()
    }

    /** Sends [last], then closes. The socket is cut off after a second even if that doesn't get through. */
    fun close(last: Msg? = null) {
        if (ending) return
        if (!started) return shut()
        if (last != null) outbox.offer(last)
        ending = true
        if (!outbox.offer(END)) shut()
        loop.after(1_000) { shut() } ?: shut()
    }

    private fun shut() {
        ending = true
        try { socket.close() } catch (_: IOException) { }
        outbox.clear()
        outbox.offer(END)
    }

    private companion object {
        const val OUTBOX = 256
        val PING = msg("ping")
        val END = msg("end")
    }
}
