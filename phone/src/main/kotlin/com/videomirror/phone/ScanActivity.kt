package com.videomirror.phone

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.videomirror.core.PairLink
import com.videomirror.rtc.CameraSender
import com.videomirror.rtc.Graphics
import com.videomirror.rtc.Quality
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/** Reads the QR code on the TV. Nothing that this camera sees leaves the phone. */
class ScanActivity : AppCompatActivity() {
    private val graphics = Graphics()
    private lateinit var view: SurfaceViewRenderer
    private lateinit var camera: CameraSender
    private val finder = QrFinder { link -> runOnUiThread { finishWith(link) } }

    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) { yes ->
        if (yes) open() else say(R.string.scan_needs_camera)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan)
        view = findViewById(R.id.preview)
        view.init(graphics.context, null)
        view.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
        camera = CameraSender(this, graphics, tell = {}, events = object : CameraSender.Events {
            override fun onCamera(front: Boolean) {}
            override fun onCameraTrouble(trouble: CameraSender.Trouble) = say(R.string.camera_in_use)
            override fun onPath(state: CameraSender.Path) {}
        })
        camera.showOn { frame ->
            view.onFrame(frame)
            finder.onFrame(frame)
        }
        findViewById<View>(R.id.close).setOnClickListener { finish() }
        if (!allowed()) ask.launch(Manifest.permission.CAMERA)
    }

    private fun allowed() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED

    override fun onStart() {
        super.onStart()
        if (allowed()) open()
    }

    override fun onStop() {
        camera.closeCamera()
        super.onStop()
    }

    override fun onDestroy() {
        camera.release()
        view.release()
        graphics.release()
        super.onDestroy()
    }

    private fun open() = camera.openCamera(useFront = false, Quality.FULL_HD)

    private fun say(text: Int) = findViewById<TextView>(R.id.note).setText(text)

    private fun finishWith(link: PairLink) {
        if (isFinishing) return
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        setResult(RESULT_OK, Intent().setData(Uri.parse(link.toString())))
        finish()
    }
}

/** Looks for a TV's QR code in a few frames each second. */
class QrFinder(private val onFound: (PairLink) -> Unit) : VideoSink {
    private val reader = QRCodeReader()
    private var last = 0L
    private var done = false

    override fun onFrame(frame: VideoFrame) {
        val now = SystemClock.elapsedRealtime()
        if (done || now - last < EVERY) return
        last = now
        val (grey, width, height) = grey(frame) ?: return
        val text = read(grey, width, height) ?: return
        val link = PairLink.parse(text) ?: return
        done = true
        onFound(link)
    }

    private fun grey(frame: VideoFrame): Triple<ByteArray, Int, Int>? {
        val picture = frame.buffer.toI420() ?: return null
        try {
            val out = ByteArray(picture.width * picture.height)
            val from = picture.dataY
            for (row in 0 until picture.height) {
                from.position(row * picture.strideY)
                from.get(out, row * picture.width, picture.width)
            }
            return Triple(out, picture.width, picture.height)
        } finally {
            picture.release()
        }
    }

    private fun read(grey: ByteArray, width: Int, height: Int): String? = try {
        val source = PlanarYUVLuminanceSource(grey, width, height, 0, 0, width, height, false)
        reader.decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: ReaderException) {
        null
    } finally {
        reader.reset()
    }

    private companion object {
        const val EVERY = 150L
    }
}
