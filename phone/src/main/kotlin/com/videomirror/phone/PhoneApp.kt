package com.videomirror.phone

import android.app.Application
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import com.videomirror.core.LinkState
import com.videomirror.core.LocalAddress
import com.videomirror.core.Msg
import com.videomirror.core.PhoneClient
import com.videomirror.core.TvAddress
import com.videomirror.core.TvFinder
import com.videomirror.shared.HomeNetwork
import com.videomirror.shared.Identity
import com.videomirror.shared.TvStore
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArraySet

class PhoneApp : Application() {
    /** The connection to the TV. It belongs to the app, so it survives going from one screen to the next. */
    val link by lazy { TvLink(this) }
}

/** Draws behind the system bars, with light icons, because the app is dark whatever the phone's own theme is. */
fun ComponentActivity.goEdgeToEdge() {
    val dark = SystemBarStyle.dark(Color.TRANSPARENT)
    enableEdgeToEdge(dark, dark)
}

val Context.link: TvLink get() = (applicationContext as PhoneApp).link

/** [PhoneClient] for screens: use it from the main thread, and it answers on the main thread. */
class TvLink(context: Context) {
    interface Watcher {
        fun onLink(state: LinkState)
        fun onMessage(m: Msg) {}
    }

    val network = HomeNetwork(context)
    val tvs = TvStore(context)
    private val main = Handler(Looper.getMainLooper())
    private val watchers = CopyOnWriteArraySet<Watcher>()

    var state: LinkState = LinkState.Off
        private set

    private val client = PhoneClient(
        Identity.of(context, context.getString(R.string.this_phone)), tvs,
        object : PhoneClient.Events {
            override fun onLink(state: LinkState) { main.post { take(state) } }
            override fun onMessage(m: Msg) { main.post { watchers.forEach { it.onMessage(m) } } }
            override fun onProblem(t: Throwable) { android.util.Log.e("VideoMirror", "problem", t) }
        },
        newSocket = network::socket,
        find = { id -> TvFinder.find(id, prepare = network::tie, targets = ::whereToLook) },
    )

    /** Everyone on the Wi-Fi, and the places where known TVs were last time. */
    fun whereToLook(): List<InetAddress> =
        TvFinder.broadcastAddresses() + tvs.lastSeenAt().filter(LocalAddress::isPrivate).map(InetAddress::getByName)

    /** Calls to [connect] that the client hasn't started on yet. */
    private var ahead = 0

    private fun take(next: LinkState) {
        // News about an older attempt must not be mistaken for news about the latest one.
        if (next is LinkState.Connecting && ahead > 0) ahead--
        if (ahead > 0) return
        state = next
        if (next is LinkState.On) next.tv.tv?.let { tvs.sawAt(it.id, next.tv.host) }
        watchers.forEach { it.onLink(next) }
    }

    /** [watcher] hears the current state at once, and every change after that. */
    fun watch(watcher: Watcher) { watchers += watcher; watcher.onLink(state) }
    fun unwatch(watcher: Watcher) { watchers -= watcher }

    fun connect(to: TvAddress, code: String? = null) {
        ahead++
        state = LinkState.Connecting(to)
        client.connect(to, code)
    }

    fun takeOver() = client.takeOver()
    fun send(m: Msg) = client.send(m)
    fun disconnect() = client.disconnect()
}
