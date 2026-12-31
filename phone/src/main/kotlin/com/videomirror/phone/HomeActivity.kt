package com.videomirror.phone

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AnimationUtils
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.videomirror.core.LinkState
import com.videomirror.core.PairLink
import com.videomirror.core.TvAddress
import com.videomirror.core.TvFinder
import com.videomirror.core.parseTypedAddress
import kotlin.concurrent.thread

/** Finds TVs and connects to one. */
class HomeActivity : AppCompatActivity(), TvLink.Watcher {
    private val found = LinkedHashMap<String, TvAddress>()
    @Volatile private var searching = 0
    private var watching: AutoCloseable? = null

    /** True from the moment someone picks a TV on this screen until it works out or fails. */
    private var trying = false
    private var pairing: Pairing? = null
    private var dialog: AlertDialog? = null

    private val scan = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.dataString?.let(PairLink::parse)?.let(::join)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        goEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.page)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<View>(R.id.scan).setOnClickListener { scan.launch(Intent(this, ScanActivity::class.java)) }
        findViewById<View>(R.id.type_address).setOnClickListener { askForAddress() }
        findViewById<View>(R.id.wifi_settings).setOnClickListener { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        findViewById<View>(R.id.about).setOnClickListener { startActivity(Intent(this, AboutActivity::class.java)) }
        if (savedInstanceState == null) openLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openLink(intent)
    }

    /** The TV's QR code, read by another camera app. */
    private fun openLink(intent: Intent) {
        intent.dataString?.let(PairLink::parse)?.let(::join)
    }

    private fun join(link: PairLink) {
        trying = true
        this.link.connect(link.address, link.code)
    }

    override fun onStart() {
        super.onStart()
        // Coming back from the camera screen ends the connection.
        if (!trying && link.state !is LinkState.Connecting) link.disconnect()
        link.watch(this)
        watching = link.network.watch(::look)
        look()
    }

    override fun onStop() {
        searching++
        watching?.close()
        link.unwatch(this)
        super.onStop()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        pairing?.close()
        super.onDestroy()
    }

    // ---- Finding TVs ----

    private fun look() {
        val mine = ++searching
        val online = link.network.isThere
        if (!online) found.clear()
        val missed = HashMap<String, Int>()
        show(online, waited = false)
        // Keep looking for as long as the screen is open, because the TV app may be opened later.
        // Without Wi-Fi this still works when the TV uses this phone's own hotspot.
        thread(name = "vm-find", isDaemon = true) {
            var sweeps = 0
            while (mine == searching) {
                val seen = HashSet<String>()
                TvFinder.scan(SWEEP, prepare = link.network::tie, targets = link::whereToLook, done = { mine != searching }) { tv ->
                    seen += tv.tv!!.id
                    runOnUiThread { if (mine == searching) { found[tv.tv!!.id] = tv; show(true, waited = false) } }
                }
                sweeps++
                val now = sweeps
                runOnUiThread {
                    if (mine == searching && !isFinishing) {
                        // Answers get lost on busy Wi-Fi, so a TV stays listed until it's quiet twice in a row.
                        found.keys.forEach { missed[it] = if (it in seen) 0 else (missed[it] ?: 0) + 1 }
                        found.keys.removeAll { (missed[it] ?: 0) >= 2 }
                        show(online || found.isNotEmpty(), waited = now >= 2)
                    }
                }
            }
        }
    }

    private fun show(online: Boolean, waited: Boolean) {
        fun part(id: Int, yes: Boolean) { findViewById<View>(id).visibility = if (yes) View.VISIBLE else View.GONE }
        part(R.id.no_wifi, !online)
        part(R.id.looking, online && found.isEmpty())
        part(R.id.not_found, online && found.isEmpty() && waited)
        val list = findViewById<LinearLayout>(R.id.tvs)
        val shown = found.values.sortedWith(compareBy({ !link.tvs.knows(it.tv!!.id) }, { it.tv!!.name.lowercase() }))
        // Rows are reused, so a row doesn't jump away under a finger while the list refreshes.
        while (list.childCount > shown.size) list.removeViewAt(list.childCount - 1)
        while (list.childCount < shown.size) LayoutInflater.from(this).inflate(R.layout.row_tv, list, true)
        shown.forEachIndexed { i, tv ->
            val row = list.getChildAt(i)
            val paired = link.tvs.knows(tv.tv!!.id)
            row.findViewById<TextView>(R.id.name).text = tv.tv!!.name
            row.findViewById<TextView>(R.id.note).setText(if (paired) R.string.tv_paired else R.string.tv_new)
            row.setOnClickListener { pick(tv) }
        }
    }

    private fun pick(tv: TvAddress) {
        trying = true
        link.connect(tv)
    }

    private fun askForAddress() {
        val view = layoutInflater.inflate(R.layout.dialog_address, null)
        val field = view.findViewById<EditText>(R.id.address)
        val note = view.findViewById<TextView>(R.id.address_note)
        val edge = (24 * resources.displayMetrics.density).toInt()
        val d = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.address_title)
            .setView(view)
            // Dialogs usually keep far away from the top and bottom, but here the keyboard needs the room.
            .setBackgroundInsetTop(edge)
            .setBackgroundInsetBottom(edge)
            .setPositiveButton(R.string.connect, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        fun go() {
            val address = parseTypedAddress(field.text.toString())
            if (address == null) {
                note.setText(R.string.address_error)
                note.setTextColor(getColor(com.videomirror.shared.R.color.live))
            } else {
                d.dismiss()
                pick(address)
            }
        }
        field.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_GO) { go(); true } else false }
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        show(d)
        // Set after showing, so that a typo doesn't close the dialog.
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { go() }
        field.requestFocus()
    }

    // ---- Connecting ----

    override fun onLink(state: LinkState) {
        if (!trying) return
        when (state) {
            is LinkState.Connecting -> (pairing ?: Pairing().also { pairing = it }).connecting(state.to)
            is LinkState.NeedsCode -> (pairing ?: Pairing().also { pairing = it }).askForCode(state)
            is LinkState.On -> {
                trying = false
                closePairing()
                startActivity(Intent(this, CameraActivity::class.java))
            }
            is LinkState.Busy -> {
                closePairing()
                show(
                    MaterialAlertDialogBuilder(this)
                        .setTitle(getString(R.string.busy_title, state.who))
                        .setMessage(getString(R.string.busy_text, state.who))
                        .setPositiveButton(R.string.busy_switch) { _, _ -> link.takeOver() }
                        .setNegativeButton(R.string.cancel) { _, _ -> stopTrying() }
                        .setOnCancelListener { stopTrying() }
                        .create(),
                )
            }
            is LinkState.Failed ->
                if (state.why == LinkState.Why.WAIT) {
                    (pairing ?: Pairing().also { pairing = it }).wait(state)
                } else {
                    trying = false
                    closePairing()
                    show(MaterialAlertDialogBuilder(this).setTitle(R.string.failed_title).setMessage(explain(state)).setPositiveButton(R.string.ok, null).create())
                }
            LinkState.Off, is LinkState.Lost -> {}
        }
    }

    private fun stopTrying() {
        trying = false
        link.disconnect()
        closePairing()
    }

    private fun closePairing() {
        pairing?.close()
        pairing = null
    }

    private fun show(d: AlertDialog) {
        dialog?.dismiss()
        dialog = d
        d.show()
    }

    /** The sheet that shows progress and asks for the code. */
    private inner class Pairing {
        private val view = layoutInflater.inflate(R.layout.sheet_code, null as ViewGroup?)
        private val title = view.findViewById<TextView>(R.id.title)
        private val note = view.findViewById<TextView>(R.id.note)
        private val busy = view.findViewById<View>(R.id.busy)
        private val field = view.findViewById<CodeField>(R.id.code)
        private var tv: TvAddress? = null
        private var countdown = 0
        private val sheet = BottomSheetDialog(this@HomeActivity).apply {
            setContentView(view)
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            behavior.skipCollapsed = true
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setOnCancelListener { pairing = null; stopTrying() }
            show()
        }
        private val tick = object : Runnable {
            override fun run() {
                if (countdown <= 0) {
                    tv?.let { ask(it, getString(R.string.code_new), bad = false) }
                } else {
                    note.text = resources.getQuantityString(R.plurals.code_wait, countdown, countdown)
                    countdown--
                    view.postDelayed(this, 1_000)
                }
            }
        }

        private fun nameOf(tv: TvAddress) = tv.tv?.name ?: tv.toString()

        fun connecting(to: TvAddress) {
            tv = to
            view.removeCallbacks(tick)
            busy.visibility = View.VISIBLE
            field.isEnabled = false
            note.setTextColor(getColor(com.videomirror.shared.R.color.text_soft))
            // While a typed code is being checked, the boxes stay where they are.
            if (field.visibility != View.VISIBLE) {
                title.text = getString(R.string.connecting, nameOf(to))
                note.text = ""
            }
        }

        fun askForCode(state: LinkState.NeedsCode) {
            if (state.wrong) {
                field.startAnimation(AnimationUtils.loadAnimation(this@HomeActivity, R.anim.shake))
                ask(state.tv, getString(R.string.code_wrong), bad = true)
            } else {
                ask(state.tv, getString(R.string.code_note), bad = false)
            }
        }

        private fun ask(to: TvAddress, text: String, bad: Boolean) {
            tv = to
            busy.visibility = View.GONE
            title.text = getString(R.string.code_title, nameOf(to))
            note.text = text
            note.setTextColor(getColor(if (bad) com.videomirror.shared.R.color.live else com.videomirror.shared.R.color.text_soft))
            field.visibility = View.VISIBLE
            field.isEnabled = true
            field.setText("")
            field.onComplete = { link.connect(tv ?: to, it) }
            field.requestFocus()
            sheet.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        fun wait(state: LinkState.Failed) {
            tv = state.to
            busy.visibility = View.GONE
            title.setText(R.string.code_wait_title)
            note.setTextColor(getColor(com.videomirror.shared.R.color.text_soft))
            field.visibility = View.VISIBLE
            field.setText("")
            field.isEnabled = false
            countdown = maxOf(1, state.waitSeconds)
            view.removeCallbacks(tick)
            tick.run()
        }

        fun close() {
            view.removeCallbacks(tick)
            sheet.setOnCancelListener(null)
            sheet.dismiss()
        }
    }

    private companion object {
        const val SWEEP = 3_000L
    }
}

/** What went wrong, in words that say what to do about it. */
fun android.content.Context.explain(state: LinkState.Failed): String {
    val tv = state.to.tv?.name ?: state.to.toString()
    return when (state.why) {
        LinkState.Why.UNREACHABLE -> getString(R.string.failed_unreachable, tv)
        LinkState.Why.WAIT -> resources.getQuantityString(R.plurals.code_wait, state.waitSeconds, state.waitSeconds)
        LinkState.Why.VERSION -> getString(R.string.failed_version)
        LinkState.Why.NOT_GENUINE -> getString(R.string.failed_not_genuine, tv)
        LinkState.Why.ENDED -> getString(R.string.failed_ended, tv)
        LinkState.Why.REPLACED -> getString(R.string.failed_replaced, state.detail)
        LinkState.Why.GONE -> getString(R.string.failed_gone, tv)
    }
}
