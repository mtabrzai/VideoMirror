package com.videomirror.tv

import android.app.Dialog
import android.graphics.drawable.BitmapDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.videomirror.core.Msg
import com.videomirror.core.PairLink
import com.videomirror.core.Peer
import com.videomirror.core.Seat
import com.videomirror.core.TvAddress
import com.videomirror.core.TvBeacon
import com.videomirror.core.TvServer
import com.videomirror.core.flag
import com.videomirror.core.text
import com.videomirror.core.type
import com.videomirror.rtc.Graphics
import com.videomirror.rtc.MirrorReceiver
import com.videomirror.rtc.PictureStats
import com.videomirror.shared.HomeNetwork
import com.videomirror.shared.Identity
import com.videomirror.shared.OpenEar
import com.videomirror.shared.PhoneStore
import com.videomirror.shared.WifiBoost
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import kotlin.concurrent.thread

/** The whole TV app: a lobby with the room code, and the picture from the phone. */
open class TvActivity : ComponentActivity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var me: Peer
    private lateinit var phones: PhoneStore
    private lateinit var network: HomeNetwork
    private lateinit var wifi: WifiBoost
    private lateinit var ear: OpenEar
    private lateinit var graphics: Graphics
    private lateinit var receiver: MirrorReceiver
    private lateinit var video: SurfaceViewRenderer
    private var server: TvServer? = null
    private var beacon: TvBeacon? = null
    private var watching: AutoCloseable? = null

    /** What the phone last said about its camera. */
    private var camera: Msg = emptyMap()
    private var seat: Seat = Seat.Empty
    private var code = ""
    private var port = 0
    private var hasPicture = false
    private var fill = false
    private var stats: PictureStats? = null
    private var question: Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tv)
        me = Identity.of(this, getString(R.string.this_tv))
        phones = PhoneStore(this)
        network = HomeNetwork(this)
        wifi = WifiBoost(this)
        ear = OpenEar(this)
        code = savedInstanceState?.getString(CODE) ?: firstCode()

        graphics = Graphics()
        video = findViewById(R.id.video)
        video.init(graphics.context, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {}
            override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                val wide = (width > height) == (rotation % 180 == 0)
                Log.i(TAG, if (wide) "picture is wide" else "picture is upright")
            }
        })
        video.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        receiver = MirrorReceiver(
            this, graphics,
            tell = { server?.send(it) },
            events = object : MirrorReceiver.Events {
                override fun onPicture() {
                    Log.i(TAG, "picture")
                    hasPicture = true
                    show()
                    showHud()
                }

                override fun onStats(stats: PictureStats) {
                    this@TvActivity.stats = stats
                    showNumbers()
                }
            },
        )
        receiver.showOn(video)

        findViewById<TextView>(R.id.step_choose).text = getString(R.string.step_choose, me.name)
        findViewById<View>(R.id.forget).setOnClickListener { askToForget() }
        findViewById<View>(R.id.code).requestFocus()
        onBackPressedDispatcher.addCallback(this, back)
        show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(CODE, code)
    }

    /** Empty means that the server makes one up. Tests need to know theirs. */
    protected open fun firstCode() = ""

    // ---- The server runs only while the app is on the screen ----

    override fun onStart() {
        super.onStart()
        if (server == null) open()
    }

    override fun onStop() {
        close()
        super.onStop()
    }

    private fun open() {
        val events = TvEvents()
        val tv = TvServer(me, phones, events)
        events.of = tv
        // Coming back to the app shows the same code, in case someone is typing it in right now.
        tv.resumeCode(code)
        server = tv
        thread {
            try { tv.start() } catch (e: java.io.IOException) { main.post { problem(e) } }
        }
        beacon = TvBeacon(me, tcpPort = { tv.port }).also { it.start() }
        ear.on = true
        watching = network.watch { showAddress() }
        showAddress()
    }

    protected open fun close() {
        if (server == null) return
        question?.dismiss()
        watching?.close()
        beacon?.stop()
        ear.on = false
        server?.stop()
        server = null
        empty()
    }

    override fun onDestroy() {
        receiver.release()
        video.release()
        graphics.release()
        super.onDestroy()
    }

    private inner class TvEvents : TvServer.Events {
        lateinit var of: TvServer

        /** What a server says after it was stopped doesn't count any more. */
        private fun now(work: () -> Unit) { main.post { if (server === of) work() } }

        override fun onListening(port: Int) = now { this@TvActivity.port = port; showAddress() }
        override fun onCode(code: String) = now { this@TvActivity.code = code; showAddress() }
        override fun onSeat(seat: Seat) = now { sit(seat) }
        override fun onMessage(m: Msg) = now { hear(m) }
        override fun onProblem(t: Throwable) = now { problem(t) }
    }

    private fun problem(t: Throwable) {
        Log.e(TAG, "problem", t)
    }

    private fun sit(next: Seat) {
        // Enough to follow what happened from a log, without names or codes.
        Log.i(TAG, when (next) { is Seat.Empty -> "seat empty"; is Seat.Held -> "seat held"; is Seat.Taken -> "seat taken" })
        val before = phoneOn(seat)
        seat = next
        back.armed = false
        when (next) {
            is Seat.Empty -> empty()
            is Seat.Held -> receiver.stop()
            is Seat.Taken -> {
                hasPicture = false
                // Another phone took over, so nothing of the first one may stay on the screen.
                if (before != null && before.id != next.phone.id) {
                    receiver.stop()
                    camera = emptyMap()
                    video.clearImage()
                    quiet(false)
                }
            }
        }
        val busy = next != Seat.Empty
        if (busy) question?.dismiss()
        // While a phone is here, no screensaver. In the lobby the TV may rest.
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        wifi.on = busy
        show()
    }

    private fun empty() {
        seat = Seat.Empty
        camera = emptyMap()
        hasPicture = false
        stats = null
        receiver.stop()
        video.clearImage()
        wifi.on = false
        quiet(false)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        show()
    }

    private fun hear(m: Msg) {
        if (m.type != "cam") return receiver.hear(m)
        val was = camera.flag("on")
        camera = m
        video.setMirror(m.flag("mirror"))
        val on = m.flag("on")
        if (on && !was || on && !hasPicture) {
            hasPicture = false
            receiver.expectPicture()
        }
        if (!on) {
            hasPicture = false
            video.clearImage()
        }
        quiet(on && m.flag("mic"))
        show()
        if (hasPicture) showHud()
    }

    // ---- What's on the screen ----

    private fun <V : View> at(id: Int): V = findViewById(id)
    private fun View.show(yes: Boolean) { visibility = if (yes) View.VISIBLE else View.GONE }

    private fun phoneOn(s: Seat): Peer? = when (s) { is Seat.Taken -> s.phone; is Seat.Held -> s.phone; is Seat.Empty -> null }

    private fun show() {
        val s = seat
        val name = phoneOn(s)?.name.orEmpty()
        val lobby = s == Seat.Empty
        val picture = s is Seat.Taken && camera.flag("on") && hasPicture
        at<View>(R.id.lobby).show(lobby)
        video.show(!lobby)
        // There's always a card to say what's going on, unless the picture itself is there.
        at<View>(R.id.card).show(!lobby && !picture)
        at<View>(R.id.scrim).show(s is Seat.Held)
        val forget = at<View>(R.id.forget)
        forget.show(lobby && !phones.isEmpty())
        if (lobby && !forget.isFocused) at<View>(R.id.code).requestFocus()
        val (title, text, busy) = when {
            // Said before anything else: a phone that's taking a break also goes quiet.
            camera.text("why") == "away" -> Triple(R.string.paused_title, R.string.paused_text, false)
            s is Seat.Held -> Triple(R.string.lost_title, R.string.lost_text, true)
            camera.flag("on") -> Triple(R.string.starting_title, R.string.starting_text, true)
            else -> Triple(R.string.joined_title, R.string.joined_text, false)
        }
        at<TextView>(R.id.card_title).text = getString(title, name)
        at<TextView>(R.id.card_text).text = getString(text, name)
        at<View>(R.id.card_busy).show(busy)
        at<View>(R.id.card_logo).show(!busy)
        at<TextView>(R.id.hud_name).text = name
        at<View>(R.id.hud_muted).show(!camera.flag("mic"))
        if (!picture) hideHud.run()
    }

    private fun showAddress() {
        val address = network.address()
        val ready = address != null && port != 0 && code.isNotEmpty()
        at<CodeView>(R.id.code).code = code
        at<View>(R.id.no_wifi).show(address == null)
        at<View>(R.id.join).show(address != null)
        at<View>(R.id.qr_card).show(address != null)
        if (!ready) return
        val here = TvAddress(address!!, port)
        at<TextView>(R.id.address).text = getString(R.string.footer, me.name, here.toString())
        val qr = QrCode.of(PairLink(here, code).toString())
        at<ImageView>(R.id.qr).setImageDrawable(BitmapDrawable(resources, qr).apply { isFilterBitmap = false; setAntiAlias(false) })
    }

    private val hideHud = Runnable {
        at<View>(R.id.hud).show(false)
        at<View>(R.id.hint).show(false)
    }

    private fun showHud(hint: CharSequence = getString(if (fill) R.string.hint_fit else R.string.hint_fill), ms: Long = 5_000) {
        at<View>(R.id.hud).show(true)
        at<TextView>(R.id.hint).apply { text = hint; show(true) }
        main.removeCallbacks(hideHud)
        main.postDelayed(hideHud, ms)
        showNumbers()
    }

    private fun showNumbers() {
        val s = stats
        at<TextView>(R.id.hud_numbers).text =
            if (s == null || s.width == 0) "" else getString(R.string.hud_numbers, minOf(s.width, s.height), s.fps)
    }

    // ---- Remote control ----

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (seat is Seat.Taken && hasPicture && event.repeatCount == 0 && keyCode in OK) {
            fill = !fill
            video.setScalingType(if (fill) RendererCommon.ScalingType.SCALE_ASPECT_FILL else RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            showHud()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Back in the lobby leaves the app. With a phone connected it takes two presses to end things. */
    private val back = object : OnBackPressedCallback(true) {
        var armed = false
        private val disarm = Runnable { armed = false; if (!hasPicture) at<View>(R.id.hint).show(false) }

        override fun handleOnBackPressed() {
            when {
                seat == Seat.Empty -> finish()
                armed -> {
                    armed = false
                    server?.disconnect()
                }
                else -> {
                    armed = true
                    if (hasPicture) showHud(getString(R.string.hint_back), 3_000)
                    else at<TextView>(R.id.hint).apply { text = getString(R.string.hint_back); show(true) }
                    main.removeCallbacks(disarm)
                    main.postDelayed(disarm, 3_000)
                }
            }
        }
    }

    private fun askToForget() {
        val ask = Dialog(this, R.style.TvDialog)
        ask.setTitle(R.string.forget_title)
        ask.setContentView(R.layout.dialog_forget)
        ask.findViewById<View>(R.id.yes).setOnClickListener {
            ask.dismiss()
            server?.forgetPhones()
            show()
            at<View>(R.id.forget).show(false)
        }
        ask.findViewById<View>(R.id.no).apply {
            setOnClickListener { ask.dismiss() }
            requestFocus() // OK pressed by mistake changes nothing.
        }
        question = ask
        ask.show()
    }

    // ---- Sound ----

    private val audio by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    private var focus: AudioFocusRequest? = null
    private var holdsFocus = false

    /** Asks other apps to stop their music while the phone's sound is playing. */
    private fun quiet(others: Boolean) {
        if (others == holdsFocus) return
        holdsFocus = others
        if (Build.VERSION.SDK_INT >= 26) {
            val request = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .build().also { focus = it }
            if (others) audio.requestAudioFocus(request) else audio.abandonAudioFocusRequest(request)
        } else {
            @Suppress("DEPRECATION")
            if (others) audio.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) else audio.abandonAudioFocus(null)
        }
    }

    private companion object {
        const val TAG = "VideoMirror"
        const val CODE = "code"
        val OK = setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A)
    }
}
