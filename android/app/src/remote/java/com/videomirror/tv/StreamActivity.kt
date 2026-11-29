package com.videomirror.tv

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Phone camera screen (remote flavor). Pairs with the TV over the WebSocket
 * using the 4-letter room code, then streams camera + microphone natively
 * (WebView getUserMedia is blocked on plain-http LAN origins, so capture is
 * done with Camera2/AudioRecord and sent as binary WebSocket frames).
 */
class StreamActivity : AppCompatActivity() {

    private lateinit var roomView: TextView
    private lateinit var statusView: TextView
    private lateinit var preview: TextureView
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private var ws: WsClient? = null
    private var streamer: CameraStreamer? = null
    private var address = ""
    private var room = ""
    private var paired = false
    private var pendingStart = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_stream)
        roomView = findViewById(R.id.stream_room)
        statusView = findViewById(R.id.stream_status)
        preview = findViewById(R.id.preview)
        startBtn = findViewById(R.id.start_btn)
        stopBtn = findViewById(R.id.stop_btn)

        address = intent.getStringExtra("address") ?: ""
        room = intent.getStringExtra("room") ?: ""
        roomView.text = "ROOM $room"
        statusView.text = "Connecting to $address …"

        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (pendingStart) {
                    pendingStart = false
                    startStreaming()
                }
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        startBtn.setOnClickListener { requestPermissionsAndStart() }
        stopBtn.setOnClickListener { stopStreaming() }

        connect()
    }

    private fun setStatus(s: String) {
        mainHandler.post { statusView.text = s }
    }

    private fun connect() {
        val parts = WsClient.splitAddress(address, MiniServer.DEFAULT_HTTP_PORT)
        val host = parts[0]
        val port = parts[1].toIntOrNull() ?: MiniServer.DEFAULT_HTTP_PORT
        thread {
            try {
                val client = WsClient(host, port, "/ws", object : WsClient.Listener {
                    override fun onOpen() {}

                    override fun onText(msg: String) {
                        try {
                            val m = JSONObject(msg)
                            when (m.optString("t")) {
                                "welcome" -> {
                                    paired = true
                                    mainHandler.post {
                                        startBtn.isEnabled = true
                                        statusView.text = "Paired with TV (room $room). Press START CAMERA."
                                    }
                                }
                                "err" -> {
                                    mainHandler.post {
                                        Toast.makeText(this@StreamActivity, m.optString("msg"), Toast.LENGTH_LONG).show()
                                        finish()
                                    }
                                }
                            }
                        } catch (ignored: Exception) {
                        }
                    }

                    override fun onBinary(data: ByteArray) {}

                    override fun onClosed() {
                        paired = false
                        mainHandler.post {
                            stopStreaming()
                            statusView.text = "Disconnected from TV."
                            startBtn.isEnabled = false
                        }
                    }
                })
                client.connect()
                ws = client
                client.sendText("{\"t\":\"hello\",\"role\":\"remote\",\"room\":\"$room\"}")
                client.readLoop()
            } catch (e: Exception) {
                mainHandler.post {
                    Toast.makeText(this, "Could not reach $address: ${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }
    }

    private fun requestPermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 42)
        } else {
            if (preview.isAvailable) startStreaming() else {
                pendingStart = true
                setStatus("Waiting for preview surface…")
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 42) return
        if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            if (preview.isAvailable) startStreaming() else {
                pendingStart = true
                setStatus("Waiting for preview surface…")
            }
        } else {
            Toast.makeText(this, "Camera and microphone permissions are required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun startStreaming() {
        val client = ws
        if (client == null || !client.isOpen || !paired) {
            setStatus("Not paired with a TV yet.")
            return
        }
        val s = CameraStreamer(this, client, Surface(preview.surfaceTexture)) { msg -> setStatus(msg) }
        streamer = s
        s.start()
        startBtn.isEnabled = false
        stopBtn.isEnabled = true
    }

    private fun stopStreaming() {
        streamer?.stop()
        streamer = null
        ws?.sendText("{\"t\":\"cam\",\"on\":false}")
        mainHandler.post {
            startBtn.isEnabled = paired
            stopBtn.isEnabled = false
            statusView.text = if (paired) "Paired with TV (room $room). Camera stopped." else statusView.text
        }
    }

    override fun onDestroy() {
        streamer?.stop()
        try {
            ws?.sendText("{\"t\":\"bye\"}")
            ws?.close()
        } catch (ignored: Exception) {
        }
        super.onDestroy()
    }
}
