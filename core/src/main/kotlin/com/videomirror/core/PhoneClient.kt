package com.videomirror.core

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import kotlin.concurrent.thread

/** TVs this phone has paired with. */
interface KnownTvs {
    fun token(tvId: String): ByteArray?
    fun remember(tv: Peer, token: ByteArray)
}

/** Where the phone's connection stands. */
sealed class LinkState {
    object Off : LinkState()
    data class Connecting(val to: TvAddress) : LinkState()

    /** The TV has to see its code. [wrong] is true when the last one didn't match. */
    data class NeedsCode(val tv: TvAddress, val wrong: Boolean) : LinkState()

    /** Someone else's phone is on this TV. [PhoneClient.takeOver] replaces it. */
    data class Busy(val tv: TvAddress, val who: String) : LinkState()
    data class On(val tv: TvAddress) : LinkState()

    /** The link dropped, and the client is trying to get it back by itself. */
    data class Lost(val tv: TvAddress) : LinkState()
    data class Failed(val to: TvAddress, val why: Why, val detail: String = "", val waitSeconds: Int = 0) : LinkState()

    enum class Why {
        /** Nothing answered at that address. */
        UNREACHABLE,

        /** Too many wrong codes. The TV shows a new one, and asks everyone to wait. */
        WAIT,

        /** One of the two apps is too old. */
        VERSION,

        /** Something answered but couldn't prove it's the TV. */
        NOT_GENUINE,

        /** The TV ended it: someone closed the app or chose "disconnect". */
        ENDED,

        /** Another phone took over. [Failed.detail] is its name. */
        REPLACED,

        /** The link dropped and didn't come back in time. */
        GONE,
    }
}

/** The phone's side: connects to a TV, pairs with it, and gets back by itself if the Wi-Fi drops. */
class PhoneClient(
    val me: Peer,
    private val known: KnownTvs,
    private val events: Events,
    private val timings: Timings = Timings(),
    /** Makes sockets that use the Wi-Fi, even if the phone prefers mobile data. */
    private val newSocket: () -> Socket = { Socket() },
    /** Looks for a TV again after its address has changed. May block for a few seconds. */
    private val find: (tvId: String) -> TvAddress? = { null },
    private val clock: () -> Long = monotonicMs,
    private val random: SecureRandom = SecureRandom(),
) {
    /** All calls come from one background thread. */
    interface Events {
        fun onLink(state: LinkState)
        fun onMessage(m: Msg)
        fun onProblem(t: Throwable) {}
    }

    private val loop = Loop("vm-phone").also { it.onCrash = events::onProblem }
    private var state: LinkState = LinkState.Off
    private var link: Link? = null

    /** Goes up whenever the person does something, so that results of older attempts are ignored. */
    private var round = 0
    private var lostAt = 0L

    /** Connects to [to]. Without a [code] this works only for a TV that this phone has paired with. */
    fun connect(to: TvAddress, code: String? = null) = loop.post {
        drop(msg("bye"))
        round++
        become(LinkState.Connecting(to))
        attempt(to, code, retry = 0)
    }

    /** Replaces the phone that's on the TV now. */
    fun takeOver() = loop.post { if (state is LinkState.Busy) link?.send(msg("takeover")) }

    fun send(m: Msg) = loop.post { if (state is LinkState.On) link?.send(m) }

    fun disconnect() = loop.post {
        round++
        drop(msg("bye"))
        if (state != LinkState.Off) become(LinkState.Off)
    }

    /** Disconnects and stops for good. */
    fun release() {
        disconnect()
        loop.post { loop.after(1_200) { loop.shutdown() } }
    }

    private fun drop(last: Msg?) {
        val old = link
        link = null
        old?.close(last)
    }

    private fun become(next: LinkState) {
        state = next
        events.onLink(next)
    }

    /** [retry] is 0 for a first try, and counts up while getting back a dropped link. */
    private fun attempt(to: TvAddress, code: String?, retry: Int) {
        val mine = round
        thread(name = "vm-dial", isDaemon = true) {
            var at = to
            val result = runCatching {
                // The router may have given the TV a new address, so look for it again now and then.
                if (retry > 0 && retry % 3 == 0 && to.tv != null) find(to.tv.id)?.let { at = it }
                dial(at, code)
            }
            loop.post {
                val new = result.getOrNull()
                if (mine != round) new?.close() else settle(at, new, result.exceptionOrNull(), code, retry)
            }
        }
    }

    private fun dial(to: TvAddress, code: String?): Link {
        val socket = newSocket()
        try {
            socket.connect(InetSocketAddress(to.host, to.port), timings.dial)
            socket.tcpNoDelay = true
            socket.soTimeout = timings.handshake
            val secured = Handshake(FrameIo(socket.getInputStream(), socket.getOutputStream()), me, random).asPhone { tv, tvKnowsMe ->
                if (code != null) Proof.Code(code)
                else known.token(tv.id)?.takeIf { tvKnowsMe }?.let { Proof.Token(it) }
            }
            return Link(secured.peer, socket, secured.channel, loop, timings, clock)
        } catch (e: Throwable) {
            socket.closeQuietly()
            throw e
        }
    }

    private fun settle(to: TvAddress, new: Link?, error: Throwable?, code: String?, retry: Int) {
        if (new != null) return greet(to.copy(tv = new.peer), new)
        when (error) {
            is Handshake.NeedsCode -> become(LinkState.NeedsCode(to.copy(tv = error.tv), wrong = false))
            is Refused -> when (error.why) {
                Refused.CODE ->
                    if (error.waitSeconds > 0) become(LinkState.Failed(to, LinkState.Why.WAIT, waitSeconds = error.waitSeconds))
                    else become(LinkState.NeedsCode(to, wrong = true))
                Refused.WAIT -> become(LinkState.Failed(to, LinkState.Why.WAIT, waitSeconds = error.waitSeconds))
                Refused.VERSION -> become(LinkState.Failed(to, LinkState.Why.VERSION))
                Refused.UNKNOWN_PHONE -> become(LinkState.NeedsCode(to, wrong = false))
                else -> become(LinkState.Failed(to, LinkState.Why.NOT_GENUINE))
            }
            is IOException, is SecurityException, is IllegalArgumentException -> if (code == null && retry > 0) {
                if (clock() - lostAt > timings.retryFor) become(LinkState.Failed(to, LinkState.Why.GONE))
                else tryAgain(to, retry + 1)
            } else {
                become(LinkState.Failed(to, LinkState.Why.UNREACHABLE))
            }
            else -> {
                error?.let(events::onProblem)
                become(LinkState.Failed(to, LinkState.Why.UNREACHABLE))
            }
        }
    }

    private fun tryAgain(to: TvAddress, retry: Int) {
        val mine = round
        val wait = timings.retrySteps[minOf(retry - 1, timings.retrySteps.size - 1)]
        loop.after(wait) { if (mine == round) attempt(to, null, retry) }
    }

    private fun greet(tv: TvAddress, new: Link) {
        link = new
        val mine = round
        new.start(
            onMessage = { m -> if (new === link) hear(tv, m) },
            onClosed = {
                if (new === link) {
                    link = null
                    val was = state
                    if (mine == round) when {
                        was is LinkState.On -> {
                            lostAt = clock()
                            become(LinkState.Lost(tv))
                            tryAgain(tv, 1)
                        }
                        // Dropped again before the TV said welcome, so carry on with the retries.
                        was is LinkState.Lost ->
                            if (clock() - lostAt > timings.retryFor) become(LinkState.Failed(tv, LinkState.Why.GONE))
                            else tryAgain(tv, 2)
                        else -> become(LinkState.Failed(tv, LinkState.Why.UNREACHABLE))
                    }
                }
            },
        )
    }

    private fun hear(tv: TvAddress, m: Msg) {
        when (m.type) {
            "paired" -> m.text("token")?.hexToBytes()?.takeIf { it.size == 32 }?.let { known.remember(tv.tv!!, it) }
            "welcome" -> become(LinkState.On(tv))
            "busy" -> become(LinkState.Busy(tv, Peer.cleanName(m.text("who"), "Another phone")))
            "bye" -> end(LinkState.Failed(tv, LinkState.Why.ENDED))
            "replaced" -> end(LinkState.Failed(tv, LinkState.Why.REPLACED, Peer.cleanName(m.text("by"), "Another phone")))
            else -> if (state is LinkState.On) events.onMessage(m)
        }
    }

    private fun end(next: LinkState) {
        round++
        drop(null)
        become(next)
    }
}
