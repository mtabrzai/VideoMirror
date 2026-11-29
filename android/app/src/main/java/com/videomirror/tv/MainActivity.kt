package com.videomirror.tv

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var connectScreen: ScrollView
    private lateinit var serverInput: EditText
    private lateinit var roomInput: EditText
    private lateinit var connectBtn: Button
    private lateinit var findBtn: Button
    private lateinit var discoveryResults: LinearLayout
    private lateinit var discoveryStatus: TextView
    private lateinit var connectError: TextView
    private lateinit var connectLoading: TextView
    private val prefs by lazy { getSharedPreferences("videomirror", MODE_PRIVATE) }
    private val tvMode by lazy { resources.getBoolean(R.bool.tv_mode) }
    private var server: MiniServer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun assetSource() = MiniServer.AssetSource { path ->
        assets.open("web$path").use { it.readBytes() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.web)
        connectScreen = findViewById(R.id.connect_screen)
        serverInput = findViewById(R.id.server_input)
        roomInput = findViewById(R.id.room_input)
        connectBtn = findViewById(R.id.connect_btn)
        findBtn = findViewById(R.id.find_btn)
        discoveryResults = findViewById(R.id.discovery_results)
        discoveryStatus = findViewById(R.id.discovery_status)
        connectError = findViewById(R.id.connect_error)
        connectLoading = findViewById(R.id.connect_loading)

        // The room-code field and FIND TV only make sense on the phone app.
        roomInput.visibility = if (tvMode) View.GONE else View.VISIBLE
        findBtn.visibility = if (tvMode) View.GONE else View.VISIBLE

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // the TV must autoplay the mirrored audio without a user gesture
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                connectLoading.visibility = View.GONE
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    val msg = error?.description?.toString()
                    showConnectScreen(msg ?: "Could not load the page. Check that both devices are on the same Wi-Fi.")
                }
            }
        }
        webView.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_BACK) {
                if (connectScreen.visibility == View.VISIBLE) finish() else finish()
                true
            } else {
                false
            }
        }

        connectBtn.setOnClickListener {
            if (tvMode) startTvServer() else connectRemote()
        }
        serverInput.setOnEditorActionListener { _, _, _ ->
            if (tvMode) startTvServer() else connectRemote()
            true
        }
        findBtn.setOnClickListener { findTv() }

        if (tvMode) {
            startTvServer()
        } else {
            val saved = prefs.getString("url", null)
            if (!saved.isNullOrEmpty()) {
                serverInput.setText(saved)
            } else {
                val d = getString(R.string.default_url)
                if (d.isNotEmpty()) serverInput.setText(d)
            }
            showConnectScreen(null)
        }
    }

    private fun showConnectScreen(error: String?) {
        connectScreen.visibility = View.VISIBLE
        connectLoading.visibility = View.GONE
        if (error != null) connectError.text = error else connectError.text = ""
    }

    private fun loadUrl(url: String) {
        connectScreen.visibility = View.GONE
        connectError.text = ""
        connectLoading.visibility = View.VISIBLE
        webView.loadUrl(url)
    }

    // ---------- Fire TV mode: the mirror server runs inside this app ----------

    private fun startTvServer() {
        val existing = server
        if (existing != null) {
            loadUrl("http://127.0.0.1:${existing.port}/")
            return
        }
        connectLoading.visibility = View.VISIBLE
        connectError.text = getString(R.string.starting_server)
        thread {
            try {
                val s = MiniServer(assetSource(), android.os.Build.MODEL ?: "VideoMirror TV")
                val port = try {
                    s.start(MiniServer.DEFAULT_HTTP_PORT)
                } catch (e: java.net.BindException) {
                    s.start(0)
                }
                server = s
                runOnUiThread { loadUrl("http://127.0.0.1:$port/") }
            } catch (e: Exception) {
                runOnUiThread {
                    connectLoading.visibility = View.GONE
                    showConnectScreen("Could not start the mirror server on this TV: ${e.message}. Tap CONNECT to retry.")
                }
            }
        }
    }

    // ---------- phone remote mode: discover the TV, then open the camera screen ----------

    private fun findTv() {
        discoveryStatus.text = "Searching for TVs on this Wi-Fi…"
        discoveryResults.removeAllViews()
        thread {
            try {
                val found = Discovery.probe(2500)
                mainHandler.post {
                    if (found.isEmpty()) {
                        discoveryStatus.text = "No TV found — enter its address manually (shown on the TV app's CONNECT screen via MENU)."
                    } else {
                        discoveryStatus.text = "Found ${found.size} TV(s) — tap one:"
                        for (tv in found) {
                            val b = Button(this).apply {
                                text = tv.toString()
                                setOnClickListener {
                                    serverInput.setText("${tv.ip}:${tv.port}")
                                    discoveryStatus.text = "Selected ${tv.name}"
                                }
                            }
                            discoveryResults.addView(b)
                        }
                    }
                }
            } catch (e: Exception) {
                mainHandler.post { discoveryStatus.text = "Discovery failed: ${e.message}" }
            }
        }
    }

    private fun connectRemote() {
        connectError.text = ""
        val raw = serverInput.text.toString().trim()
            .removePrefix("http://").removePrefix("https://").removeSuffix("/")
        if (raw.isEmpty()) {
            connectError.text = "Enter the TV address or tap FIND TV."
            return
        }
        val room = roomInput.text.toString().trim().uppercase()
        if (room.length != 4) {
            connectError.text = "Enter the 4-letter room code shown on the TV."
            return
        }
        val parts = WsClient.splitAddress(raw, MiniServer.DEFAULT_HTTP_PORT)
        prefs.edit().putString("url", raw).apply()
        // StreamActivity only exists in the remote flavor; reference it by name so
        // the shared MainActivity still compiles in the tv flavor.
        val intent = Intent().setClassName(packageName, "com.videomirror.tv.StreamActivity")
            .putExtra("address", "${parts[0]}:${parts[1]}")
            .putExtra("room", room)
        startActivity(intent)
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        super.onDestroy()
    }
}
