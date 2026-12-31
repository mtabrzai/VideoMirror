package com.videomirror.phone

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.videomirror.core.LinkState
import com.videomirror.core.Msg
import com.videomirror.core.msg
import com.videomirror.rtc.CameraSender
import com.videomirror.rtc.Graphics
import com.videomirror.rtc.Quality
import com.videomirror.shared.WifiBoost
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import java.util.Locale

/** The camera, with a TV on the other end. Only the owner of the phone sees the picture until Start is tapped. */
class CameraActivity : AppCompatActivity(), TvLink.Watcher, CameraSender.Events {
    private lateinit var prefs: SharedPreferences
    private lateinit var wifi: WifiBoost
    private val graphics = Graphics()
    private lateinit var preview: SurfaceViewRenderer
    private lateinit var camera: CameraSender
    private val main = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    private var saysBlocked = false

    /** Someone tapped Start, and nobody has tapped Stop since. */
    private var live = false
    private var liveSince = 0L
    private var front = true
    private var cameraRuns = false
    private var onScreen = false
    private var path = CameraSender.Path.CONNECTING
    private var state: LinkState = LinkState.Off

    private var sound: Boolean
        get() = prefs.getBoolean("sound", true)
        set(v) = prefs.edit().putBoolean("sound", v).apply()
    private var mirror: Boolean
        get() = prefs.getBoolean("mirror", true)
        set(v) = prefs.edit().putBoolean("mirror", v).apply()
    private var quality: String
        get() = prefs.getString("quality", null) ?: AUTO
        set(v) = prefs.edit().putString("quality", v).apply()

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { yes ->
        if (yes) openCamera() else showPermission(refused = true)
    }
    private val askSound = registerForActivityResult(ActivityResultContracts.RequestPermission()) { yes ->
        val wasLive = live
        sound = yes
        goLive()
        if (!yes) say(R.string.no_mic) else if (wasLive) say(R.string.sound_is_on, 1_800)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        goEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (link.state !is LinkState.On && link.state !is LinkState.Lost) {
            // The system brought this screen back after closing the app, so there's no TV any more.
            super.finish()
        }
        setContentView(R.layout.activity_camera)
        prefs = getSharedPreferences("camera", MODE_PRIVATE)
        wifi = WifiBoost(this)
        front = prefs.getBoolean("front", true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ViewCompat.setOnApplyWindowInsetsListener(at(R.id.overlay)) { v, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }

        preview = findViewById(R.id.preview)
        preview.init(graphics.context, null)
        preview.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        preview.setMirror(front)
        camera = CameraSender(this, graphics, tell = link::send, events = this)
        camera.showOn(preview)

        at<View>(R.id.close).setOnClickListener { finish() }
        at<View>(R.id.start).setOnClickListener { if (live) stop() else start() }
        at<View>(R.id.flip).setOnClickListener { flip() }
        at<View>(R.id.flip).visibility = if (camera.hasBothCameras()) View.VISIBLE else View.INVISIBLE
        at<View>(R.id.sound).setOnClickListener { toggleSound() }
        at<View>(R.id.more).setOnClickListener { showMore() }
        at<View>(R.id.zoom).setOnClickListener { camera.zoom = 1f; showZoom() }
        at<View>(R.id.allow).setOnClickListener { askForCamera() }
        gestures()
        arrange(resources.configuration)
    }

    private fun <V : View> at(id: Int): V = findViewById(id)

    /** Dialogs bring the system bars back, so hide them again each time the camera has the screen to itself. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onStart() {
        super.onStart()
        if (isFinishing) return
        onScreen = true
        link.watch(this)
        when {
            allowed(Manifest.permission.CAMERA) -> openCamera()
            !asked -> { asked = true; askCamera.launch(Manifest.permission.CAMERA) }
            else -> showPermission(refused = true)
        }
    }

    private var asked = false

    override fun onStop() {
        onScreen = false
        link.unwatch(this)
        cameraRuns = false
        // Android doesn't let apps film from the background, so tell the TV that this is a break.
        camera.setLive(live = false, mic = false)
        camera.closeCamera()
        camera.disconnect()
        if (!isFinishing) tellTv()
        wifi.on = false
        // The link may drop and return while nobody is looking, so start afresh when this screen is back.
        state = LinkState.Off
        super.onStop()
    }

    override fun finish() {
        link.disconnect()
        super.finish()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        main.removeCallbacksAndMessages(null)
        camera.release()
        preview.release()
        graphics.release()
        super.onDestroy()
    }

    // ---- Permission ----

    private fun allowed(what: String) = ContextCompat.checkSelfPermission(this, what) == PackageManager.PERMISSION_GRANTED

    private fun askForCamera() {
        // After two refusals Android stops asking, and only the settings help.
        if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) askCamera.launch(Manifest.permission.CAMERA)
        else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun showPermission(refused: Boolean) {
        at<View>(R.id.permission).visibility = if (refused) View.VISIBLE else View.GONE
        at<View>(R.id.controls).visibility = if (refused) View.GONE else View.VISIBLE
    }

    // ---- Camera ----

    private fun pickedQuality() = when (quality) {
        SHARP -> Quality.FULL_HD
        LIGHT -> Quality.LIGHT
        else -> Quality.best()
    }

    private fun openCamera() {
        showPermission(refused = false)
        camera.openCamera(front, pickedQuality())
    }

    override fun onCamera(front: Boolean) {
        this.front = front
        cameraRuns = true
        prefs.edit().putBoolean("front", front).apply()
        preview.setMirror(front)
        at<View>(R.id.trouble).visibility = View.GONE
        showZoom()
        feed()
    }

    override fun onCameraTrouble(trouble: CameraSender.Trouble) {
        cameraRuns = false
        feed()
        at<TextView>(R.id.trouble).apply {
            setText(if (trouble == CameraSender.Trouble.NO_CAMERA) R.string.camera_none else R.string.camera_in_use)
            visibility = View.VISIBLE
            setOnClickListener { if (onScreen) { visibility = View.GONE; openCamera() } }
        }
    }

    private fun flip() {
        at<View>(R.id.flip).animate().rotationBy(180f).setDuration(250).start()
        camera.switchCamera()
    }

    @SuppressLint("ClickableViewAccessibility") // The button does the same as the double tap, and zoom isn't essential.
    private fun gestures() {
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                camera.zoom *= d.scaleFactor
                showZoom()
                return true
            }

            override fun onScaleEnd(d: ScaleGestureDetector) {
                if (camera.zoom < 1.05f) camera.zoom = 1f
                showZoom()
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onDoubleTap(e: MotionEvent): Boolean { flip(); return true }
        })
        at<View>(R.id.touch).setOnTouchListener { _, e ->
            pinch.onTouchEvent(e)
            if (!pinch.isInProgress) taps.onTouchEvent(e)
            true
        }
    }

    private fun showZoom() {
        val times = String.format(Locale.getDefault(), "%.1f", camera.zoom)
        at<TextView>(R.id.zoom).apply {
            text = getString(R.string.zoom, times)
            contentDescription = getString(R.string.zoom_reset, times)
            visibility = if (camera.zoom > 1f) View.VISIBLE else View.GONE
        }
    }

    // ---- Going live ----

    private fun start() {
        at<View>(R.id.start).performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        if (prefs.contains("sound")) startWithSoundOrWithout() else askAboutSound()
    }

    /** Asked once, before the first Start. In the same room, the phone hears the TV and the sound goes round in circles. */
    private fun askAboutSound() {
        fun pick(yes: Boolean) {
            sound = yes
            startWithSoundOrWithout()
        }
        show(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.sound_question)
                .setMessage(R.string.sound_question_text)
                .setPositiveButton(R.string.sound_yes) { _, _ -> pick(true) }
                .setNegativeButton(R.string.sound_no) { _, _ -> pick(false) },
        ).setCanceledOnTouchOutside(false)
    }

    private fun startWithSoundOrWithout() {
        if (sound && !allowed(Manifest.permission.RECORD_AUDIO)) askSound.launch(Manifest.permission.RECORD_AUDIO) else goLive()
    }

    private fun goLive() {
        if (live) return feed()
        live = true
        liveSince = SystemClock.elapsedRealtime()
        feed()
        if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) say(R.string.tip_sideways)
    }

    private fun stop() {
        at<View>(R.id.start).performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        live = false
        feed()
    }

    private fun toggleSound() {
        if (!sound && !allowed(Manifest.permission.RECORD_AUDIO)) {
            // Asked for right away while live, or otherwise when Start is tapped.
            sound = true
            if (live) return askSound.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            sound = !sound
        }
        say(if (sound) R.string.sound_is_on else R.string.sound_is_off, 1_800)
        feed()
    }

    private val sendsSound get() = sound && allowed(Manifest.permission.RECORD_AUDIO)

    /** Brings the sender, the TV and the buttons in line with what's wanted. */
    private fun feed() {
        val sending = live && cameraRuns && onScreen
        camera.setLive(sending, sending && sendsSound)
        wifi.on = sending
        tellTv()
        refresh()
    }

    private fun tellTv() {
        val sending = live && cameraRuns && onScreen
        link.send(msg("cam", "on" to sending, "mic" to (sending && sendsSound), "mirror" to (front && mirror), "why" to if (live && !onScreen) "away" else null))
    }

    // ---- Connection ----

    override fun onLink(state: LinkState) {
        val was = this.state
        this.state = state
        when (state) {
            is LinkState.On -> if (was !is LinkState.On) {
                camera.connect()
                feed()
            }
            is LinkState.Failed -> over(getString(R.string.over_title), explain(state), getString(R.string.reconnect)) { link.connect(state.to) }
            is LinkState.Busy -> over(getString(R.string.busy_title, state.who), getString(R.string.busy_text, state.who), getString(R.string.busy_switch)) { link.takeOver() }
            // The TV has forgotten this phone. The home screen asks for the code.
            is LinkState.NeedsCode -> over(getString(R.string.over_title), getString(R.string.failed_needs_code, state.tv.tv?.name ?: state.tv.toString()), null) {}
            is LinkState.Off -> if (!isFinishing) finish()
            is LinkState.Connecting, is LinkState.Lost -> {}
        }
        refresh()
    }

    override fun onMessage(m: Msg) = camera.hear(m)

    override fun onPath(state: CameraSender.Path) {
        path = state
        // It got through after all, for example because the phone is on another Wi-Fi now.
        if (state == CameraSender.Path.OPEN && saysBlocked) dialog?.dismiss()
        if (state == CameraSender.Path.BLOCKED && this.state is LinkState.On) {
            show(
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.blocked_title)
                    .setMessage(R.string.blocked_text)
                    .setPositiveButton(R.string.try_again) { _, _ -> camera.connect() }
                    .setNegativeButton(R.string.close) { _, _ -> finish() }
                    .setCancelable(false),
            )
            saysBlocked = true
        }
        refresh()
    }

    /** Only one dialog at a time: the newest is the one that matters. */
    private fun show(d: MaterialAlertDialogBuilder): AlertDialog {
        dialog?.dismiss()
        saysBlocked = false
        return d.show().also { dialog = it }
    }

    /** The connection has ended for a reason that people should know about. */
    private fun over(title: String, text: String, again: String?, retry: () -> Unit) {
        live = false
        camera.setLive(live = false, mic = false)
        camera.disconnect()
        if (isFinishing) return
        show(
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setMessage(text)
                .apply { if (again != null) setPositiveButton(again) { _, _ -> retry() } }
                .setNegativeButton(R.string.close) { _, _ -> finish() }
                .setCancelable(false),
        )
    }

    // ---- What's on the screen ----

    private fun refresh() {
        val tv = when (val s = state) { is LinkState.On -> s.tv; is LinkState.Lost -> s.tv; is LinkState.Connecting -> s.to; else -> null }
        tv?.tv?.name?.let { at<TextView>(R.id.tv_name).text = it }
        val linked = state is LinkState.On && path == CameraSender.Path.OPEN
        val sending = live && linked && cameraRuns
        at<TextView>(R.id.status).setText(
            when {
                state is LinkState.Lost -> R.string.status_lost
                !linked -> R.string.status_connecting
                sending -> R.string.status_live
                else -> R.string.status_ready
            },
        )
        at<View>(R.id.status_dot).isActivated = sending
        at<View>(R.id.private_note).visibility = if (!live && cameraRuns) View.VISIBLE else View.GONE
        at<ImageButton>(R.id.start).apply {
            isActivated = live
            contentDescription = getString(if (live) R.string.stop else R.string.start)
        }
        at<TextView>(R.id.start_label).setText(if (live) R.string.stop else R.string.start)
        at<ImageButton>(R.id.sound).apply {
            setImageResource(if (sound) R.drawable.ic_mic else R.drawable.ic_mic_off)
            contentDescription = getString(if (sound) R.string.sound_turn_off else R.string.sound_turn_on)
            isActivated = !sound
        }
        main.removeCallbacks(clock)
        clock.run()
    }

    private val clock = object : Runnable {
        override fun run() {
            val view = at<TextView>(R.id.time)
            view.visibility = if (live) View.VISIBLE else View.GONE
            if (!live) return
            val s = (SystemClock.elapsedRealtime() - liveSince) / 1000
            view.text = if (s < 3600) String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60) else String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
            main.postDelayed(this, 1000)
        }
    }

    private val hideTip = Runnable { at<View>(R.id.tip).visibility = View.GONE }

    private fun say(text: Int, ms: Long = 4_500) {
        at<TextView>(R.id.tip).apply { setText(text); visibility = View.VISIBLE }
        main.removeCallbacks(hideTip)
        main.postDelayed(hideTip, ms)
    }

    /** The buttons sit under the thumb: along the bottom when upright, on the right when sideways. */
    private fun arrange(c: Configuration) {
        val sideways = c.orientation == Configuration.ORIENTATION_LANDSCAPE
        at<LinearLayout>(R.id.controls).apply {
            orientation = if (sideways) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            layoutParams = (layoutParams as FrameLayout.LayoutParams).apply {
                width = if (sideways) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
                height = if (sideways) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
                gravity = if (sideways) Gravity.END else Gravity.BOTTOM
            }
            // Sideways, the camera switch belongs at the bottom, so turn the order around.
            val order = listOf(at<View>(R.id.flip), at(R.id.start_box), at(R.id.sound))
            removeAllViews()
            (if (sideways) order.reversed() else order).forEach(::addView)
        }
        val unit = resources.displayMetrics.density
        fun margins(id: Int, change: FrameLayout.LayoutParams.() -> Unit) {
            at<View>(id).layoutParams = (at<View>(id).layoutParams as FrameLayout.LayoutParams).apply(change)
        }
        margins(R.id.notes) { bottomMargin = ((if (sideways) 24 else 164) * unit).toInt() }
        // Sideways, the top bar ends where the column of buttons begins.
        margins(R.id.top) { marginEnd = if (sideways) (116 * unit).toInt() else 0 }
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        arrange(c)
    }

    private fun showMore() {
        val view = layoutInflater.inflate(R.layout.sheet_more, null as ViewGroup?)
        val sheet = BottomSheetDialog(this)
        sheet.setContentView(view)
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true
        view.findViewById<MaterialSwitch>(R.id.mirror).apply {
            isChecked = mirror
            setOnCheckedChangeListener { _, on -> mirror = on; tellTv() }
        }
        view.findViewById<RadioGroup>(R.id.quality).apply {
            check(when (quality) { SHARP -> R.id.quality_sharp; LIGHT -> R.id.quality_light; else -> R.id.quality_auto })
            setOnCheckedChangeListener { _, id ->
                quality = when (id) { R.id.quality_sharp -> SHARP; R.id.quality_light -> LIGHT; else -> AUTO }
                camera.setQuality(pickedQuality())
            }
        }
        sheet.show()
    }

    private companion object {
        const val AUTO = "auto"
        const val SHARP = "sharp"
        const val LIGHT = "light"
    }
}
