package com.videomirror.tv

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * Captures the phone camera (Camera2 -> JPEG via ImageReader) and microphone
 * (AudioRecord -> 16 kHz mono PCM) and sends both as binary WebSocket frames:
 *   [1][8-byte BE ts ms][JPEG]   video
 *   [2][8-byte BE ts ms][PCM s16le mono @ ar Hz]   audio
 * The TV server relays them verbatim to the display page.
 */
class CameraStreamer(
    private val context: android.content.Context,
    private val ws: WsClient,
    private val previewSurface: Surface,
    private val status: (String) -> Unit
) {
    companion object {
        private const val TARGET_W = 640
        private const val TARGET_H = 480
        private const val FPS = 15
        private const val FRAME_MS = 1000L / FPS
        private const val AUDIO_RATE = 16000
    }

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    @Volatile private var running = false
    private var camera: android.hardware.camera2.CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: android.media.ImageReader? = null
    private var audioThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var w = TARGET_W
    private var h = TARGET_H
    private var lastFrameMs = 0L
    private var framesSent = 0L
    private var bytesSent = 0L
    private var lastStatMs = 0L

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        val camManager = context.getSystemService(android.content.Context.CAMERA_SERVICE) as CameraManager
        cameraThread = HandlerThread("vm-camera").also { it.start() }
        cameraHandler = Handler(cameraThread!!.looper)

        val cameraId = pickBackCamera(camManager) ?: camManager.cameraIdList.firstOrNull()
        if (cameraId == null) {
            status("No camera found on this phone.")
            running = false
            return
        }
        val chars = camManager.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()
        val size = sizes.minByOrNull { kotlin.math.abs(it.width - TARGET_W) + kotlin.math.abs(it.height - TARGET_H) }
            ?: android.util.Size(TARGET_W, TARGET_H)
        w = size.width
        h = size.height

        reader = android.media.ImageReader.newInstance(w, h, ImageFormat.JPEG, 2)
        reader!!.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            val now = System.currentTimeMillis()
            if (now - lastFrameMs >= FRAME_MS) {
                lastFrameMs = now
                try {
                    val buf: ByteBuffer = img.planes[0].buffer
                    val jpeg = ByteArray(buf.remaining())
                    buf.get(jpeg)
                    ws.sendBinary(WsClient.mediaFrame(1, now, jpeg))
                    framesSent++
                    bytesSent += jpeg.size
                } catch (ignored: Exception) {
                }
            }
            img.close()
        }, cameraHandler)

        camManager.openCamera(cameraId, object : android.hardware.camera2.CameraDevice.StateCallback() {
            override fun onOpened(device: android.hardware.camera2.CameraDevice) {
                camera = device
                ws.sendText("{\"t\":\"meta\",\"w\":$w,\"h\":$h,\"fps\":$FPS,\"ar\":$AUDIO_RATE}")
                ws.sendText("{\"t\":\"cam\",\"on\":true}")
                try {
                    val builder = device.createCaptureRequest(android.hardware.camera2.CameraDevice.TEMPLATE_PREVIEW)
                    builder.addTarget(reader!!.surface)
                    builder.addTarget(previewSurface)
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    device.createCaptureSession(
                        listOf(reader!!.surface, previewSurface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                try {
                                    s.setRepeatingRequest(builder.build(), null, cameraHandler)
                                } catch (e: Exception) {
                                    status("Camera session error: ${e.message}")
                                }
                                status("Streaming $w×$h @ $FPS fps + mic to the TV")
                                startAudio()
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                status("Camera configure failed.")
                            }
                        },
                        cameraHandler
                    )
                } catch (e: Exception) {
                    status("Camera error: ${e.message}")
                }
            }
            override fun onDisconnected(device: android.hardware.camera2.CameraDevice) {
                device.close()
                status("Camera disconnected.")
            }
            override fun onError(device: android.hardware.camera2.CameraDevice, error: Int) {
                device.close()
                status("Camera error $error.")
            }
        }, cameraHandler)

        lastStatMs = System.currentTimeMillis()
        thread(name = "vm-stat") {
            while (running) {
                Thread.sleep(1000)
                val now = System.currentTimeMillis()
                val dt = (now - lastStatMs) / 1000.0
                if (dt > 0) {
                    val f = (framesSent / dt).toInt()
                    val kbps = (bytesSent * 8 / 1024 / dt).toInt()
                    status("Streaming $w×$h — $f fps · $kbps kbit/s")
                }
                framesSent = 0
                bytesSent = 0
                lastStatMs = now
            }
        }
    }

    private fun pickBackCamera(manager: CameraManager): String? {
        return try {
            manager.cameraIdList.firstOrNull { id ->
                val c = manager.getCameraCharacteristics(id)
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()
        } catch (e: Exception) {
            null
        }
    }

    private fun startAudio() {
        val minBuf = AudioRecord.getMinBufferSize(AUDIO_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            AUDIO_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 4
        )
        audioRecord = rec
        audioThread = thread(name = "vm-audio") {
            try {
                rec.startRecording()
                val buf = ByteArray(2048) // 64 ms of 16 kHz s16le mono
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        val chunk = if (n == buf.size) buf else buf.copyOf(n)
                        ws.sendBinary(WsClient.mediaFrame(2, System.currentTimeMillis(), chunk))
                        bytesSent += n
                    }
                }
            } catch (ignored: Exception) {
            } finally {
                try { rec.stop() } catch (ignored: Exception) { }
                try { rec.release() } catch (ignored: Exception) { }
            }
        }
    }

    fun stop() {
        running = false
        try { session?.close() } catch (ignored: Exception) { }
        try { camera?.close() } catch (ignored: Exception) { }
        try { reader?.close() } catch (ignored: Exception) { }
        try { audioRecord?.stop() } catch (ignored: Exception) { }
        audioThread?.interrupt()
        cameraThread?.quitSafely()
        session = null
        camera = null
        reader = null
        audioRecord = null
        audioThread = null
        cameraThread = null
    }
}
