package com.videomirror.rtc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import com.videomirror.core.Msg
import com.videomirror.core.msg
import com.videomirror.core.number
import com.videomirror.core.text
import com.videomirror.core.type
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoProcessor
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

/** How sharp the picture should be. WebRTC goes lower by itself when the Wi-Fi or the phone can't keep up. */
enum class Quality(val width: Int, val height: Int, val maxBitrate: Int) {
    LIGHT(960, 540, 2_000_000),
    HD(1280, 720, 5_000_000),
    FULL_HD(1920, 1080, 9_000_000),
    ;

    companion object {
        const val FPS = 30

        /** The best that this phone's video chip can send at full speed. */
        fun best(): Quality = if (VideoChip.canEncode(FULL_HD.width, FULL_HD.height, FPS)) FULL_HD else HD
    }
}

/**
 * The phone's camera and microphone. The camera runs as soon as [openCamera] is called, so people can
 * line up the shot, but nothing leaves the phone until [live] is on.
 *
 * Call everything from the main thread. Events come back on the main thread.
 */
class CameraSender(
    context: Context,
    private val graphics: Graphics,
    /** Sends a control message to the TV. */
    private val tell: (Msg) -> Unit,
    private val events: Events,
    private val mayUseMicrophone: () -> Boolean = { context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
) {
    interface Events {
        /** The camera is running. */
        fun onCamera(front: Boolean)
        fun onCameraTrouble(trouble: Trouble)

        /** Whether picture and sound can reach the TV. */
        fun onPath(state: Path)
    }

    enum class Trouble { NO_CAMERA, IN_USE, STOPPED }
    enum class Path { CONNECTING, OPEN, BLOCKED }

    private val app = context.applicationContext
    private val worker = Worker("vm-camera")

    // Everything below belongs to the worker thread.
    private lateinit var audioModule: JavaAudioDeviceModule
    private lateinit var factory: PeerConnectionFactory
    private lateinit var videoSource: VideoSource
    private lateinit var previewTrack: VideoTrack
    private lateinit var videoTrack: VideoTrack
    private lateinit var audioSource: AudioSource
    private lateinit var audioTrack: AudioTrack
    private val zoomer = Zoomer()
    private var preview: VideoSink? = null

    private var capturer: CameraVideoCapturer? = null
    private var surface: SurfaceTextureHelper? = null
    private var front = true
    private var quality = Quality.HD
    private var switching = false

    private var connection: PeerConnection? = null
    private var videoSender: RtpSender? = null
    private var audioSender: RtpSender? = null
    private var generation = 0L
    private var opened = false
    private var failures = 0
    private var live = false
    private var mic = false
    private var plainVideo = false

    init {
        worker.run {
            Webrtc.load(app)
            audioModule = JavaAudioDeviceModule.builder(app)
                // The microphone setting meant for filming: clear at a distance, without phone-call processing.
                .setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .createAudioDeviceModule()
            factory = PeerConnectionFactory.builder()
                .setOptions(Webrtc.networks)
                .setAudioDeviceModule(audioModule)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(graphics.context, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(graphics.context))
                .createPeerConnectionFactory()
            videoSource = factory.createVideoSource(false).apply { setVideoProcessor(zoomer) }
            // Two tracks from one camera: switching the TV's off must not turn off the preview.
            previewTrack = factory.createVideoTrack("preview", videoSource)
            videoTrack = factory.createVideoTrack("video", videoSource)
            audioSource = factory.createAudioSource(
                MediaConstraints().apply {
                    // The phone plays nothing itself, so there is no echo to cancel here.
                    mandatory += MediaConstraints.KeyValuePair("googEchoCancellation", "false")
                    mandatory += MediaConstraints.KeyValuePair("googAutoGainControl", "true")
                    mandatory += MediaConstraints.KeyValuePair("googNoiseSuppression", "true")
                    mandatory += MediaConstraints.KeyValuePair("googHighpassFilter", "true")
                },
            )
            audioTrack = factory.createAudioTrack("audio", audioSource)
        }
    }

    /** Shows what the camera sees on [sink], or stops showing it. */
    fun showOn(sink: VideoSink?) = worker.run {
        preview?.let(previewTrack::removeSink)
        preview = sink
        sink?.let(previewTrack::addSink)
    }

    // ---- Camera ----

    fun openCamera(useFront: Boolean, quality: Quality) = worker.run {
        if (capturer != null) return@run
        front = useFront
        this.quality = quality
        val cameras = cameras()
        val name = cameras.pick(front) ?: cameras.pick(!front)
        if (name == null) {
            trouble(Trouble.NO_CAMERA)
            return@run
        }
        front = cameras.isFrontFacing(name)
        val helper = SurfaceTextureHelper.create("vm-frames", graphics.context)
        val new = cameras.createCapturer(name, CameraEvents())
        surface = helper
        capturer = new
        new.initialize(helper, app, videoSource.capturerObserver)
        new.startCapture(quality.width, quality.height, Quality.FPS)
    }

    fun closeCamera() = worker.run(::shutCamera)

    private fun shutCamera() {
        val old = capturer ?: return
        capturer = null
        switching = false
        try { old.stopCapture() } catch (_: InterruptedException) { }
        old.dispose()
        surface?.dispose()
        surface = null
    }

    /** Changes between the front and the back camera. The picture keeps going to the TV. */
    fun switchCamera() = worker.run {
        val cameras = cameras()
        val name = cameras.pick(!front)
        val now = capturer
        if (switching || now == null || name == null) return@run
        switching = true
        zoomer.zoom = 1f
        now.switchCamera(
            object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFront: Boolean) = worker.run {
                    switching = false
                    if (capturer !== now) return@run
                    front = isFront
                    worker.onMain { events.onCamera(isFront) }
                }

                override fun onCameraSwitchError(error: String?) = worker.run { switching = false }
            },
            name,
        )
    }

    fun hasBothCameras(): Boolean = cameras().let { it.pick(true) != null && it.pick(false) != null }

    fun setQuality(new: Quality) = worker.run {
        if (new == quality) return@run
        quality = new
        capturer?.changeCaptureFormat(new.width, new.height, Quality.FPS)
        limitSender()
    }

    /** 1 is the whole picture. */
    var zoom: Float
        get() = zoomer.zoom
        set(value) { zoomer.zoom = value.coerceIn(1f, MAX_ZOOM) }

    private fun cameras(): CameraEnumerator =
        if (Camera2Enumerator.isSupported(app)) Camera2Enumerator(app) else Camera1Enumerator(true)

    private fun CameraEnumerator.pick(front: Boolean) =
        deviceNames.firstOrNull { if (front) isFrontFacing(it) else isBackFacing(it) }

    private fun trouble(what: Trouble) = worker.onMain { events.onCameraTrouble(what) }

    private inner class CameraEvents : CameraVideoCapturer.CameraEventsHandler {
        override fun onFirstFrameAvailable() = worker.run { worker.onMain { events.onCamera(front) } }
        override fun onCameraError(error: String?) = lost(Trouble.IN_USE)
        override fun onCameraDisconnected() = lost(Trouble.IN_USE)
        override fun onCameraFreezed(error: String?) = lost(Trouble.STOPPED)
        override fun onCameraOpening(name: String?) {}
        override fun onCameraClosed() {}

        private fun lost(what: Trouble) = worker.run {
            shutCamera()
            trouble(what)
        }
    }

    // ---- Connection ----

    /** Opens the path for picture and sound to the TV. Also call this after the link to the TV comes back. */
    fun connect() = worker.run {
        failures = 0
        open()
    }

    fun disconnect() = worker.run(::shut)

    /** Whether the TV gets the picture, and whether it gets the sound. */
    fun setLive(live: Boolean, mic: Boolean) = worker.run {
        this.live = live
        this.mic = mic
        // The first time, people allow the microphone only after connecting. The path for sound is added then.
        if (live && mic && connection != null && audioSender == null && mayUseMicrophone()) open() else feed()
    }

    private fun feed() {
        videoSender?.setTrack(if (live) videoTrack else null, false)
        val sender = audioSender ?: return
        val sound = live && mic
        sender.setTrack(if (sound) audioTrack else null, false)
        // Taking the track away only mutes: WebRTC would keep the microphone open and send silence.
        // It lets go of the microphone when the stream isn't active.
        val p = sender.parameters
        p.encodings.forEach { it.active = sound }
        sender.setParameters(p)
    }

    private fun open() {
        shut()
        opened = false
        val mine = ++generation
        worker.onMain { events.onPath(Path.CONNECTING) }
        val pc = factory.createPeerConnection(Webrtc.config(), PathWatcher(mine)) ?: return failed(mine)
        connection = pc
        val sendOnly = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf(STREAM))
        val video = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, sendOnly)
        chooseCodec(video)
        videoSender = video.sender
        // WebRTC prepares the microphone while connecting. If that isn't allowed yet, it fails and never tries again.
        if (mayUseMicrophone()) audioSender = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, sendOnly).sender
        // Start sharp instead of climbing up from a blur. Home Wi-Fi can take it, and it backs off if not.
        pc.setBitrate(200_000, 2_500_000, Quality.FULL_HD.maxBitrate + 200_000)
        feed()
        val giveUp = { _: String -> worker.run { failed(mine) } }
        pc.createOffer(
            Sdp(giveUp) { offer ->
                worker.run {
                    if (mine != generation || offer == null) return@run
                    pc.setLocalDescription(
                        Sdp(giveUp) {
                            worker.run {
                                if (mine != generation) return@run
                                limitSender()
                                tell(msg("offer", "g" to mine, "sdp" to offer.description))
                            }
                        },
                        offer,
                    )
                }
            },
            MediaConstraints(),
        )
        // At home this takes a second or two. WebRTC itself would keep trying for much longer before it says so.
        worker.later(PATH_TIMEOUT) { if (mine == generation && !opened) failed(mine) }
    }

    private fun shut() {
        generation++
        videoSender = null
        audioSender = null
        connection?.dispose()
        connection = null
    }

    private fun failed(which: Long) {
        if (which != generation) return
        shut()
        if (++failures < MAX_FAILURES) {
            val now = generation
            worker.later(1_000L * failures) { if (now == generation) open() }
        } else {
            worker.onMain { events.onPath(Path.BLOCKED) }
        }
    }

    /** Video chips are best at H.264. VP8 is the fallback that every device can do. */
    private fun chooseCodec(video: RtpTransceiver) {
        val all = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
        val first = if (!plainVideo && VideoChip.canEncode(1280, 720, Quality.FPS)) listOf("H264", "VP8") else listOf("VP8", "H264")
        val helpers = listOf("rtx", "red", "ulpfec", "flexfec-03")
        val chosen = (first + helpers).flatMap { name -> all.filter { it.name.equals(name, ignoreCase = true) } }
        if (chosen.isNotEmpty()) video.setCodecPreferences(chosen)
    }

    private fun limitSender() {
        val sender = videoSender ?: return
        val p = sender.parameters ?: return
        // People moving about look better smooth than sharp.
        p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
        p.encodings.firstOrNull()?.apply {
            maxBitrateBps = quality.maxBitrate
            maxFramerate = Quality.FPS
        }
        sender.setParameters(p)
    }

    /** Handles what the TV says about the path. */
    fun hear(m: Msg) = worker.run {
        val pc = connection
        when (m.type) {
            "answer" -> if (pc != null && m.number("g") == generation) {
                val mine = generation
                pc.setRemoteDescription(
                    Sdp({ worker.run { failed(mine) } }) {},
                    SessionDescription(SessionDescription.Type.ANSWER, m.text("sdp").orEmpty()),
                )
            }
            "ice" -> if (pc != null && m.number("g") == generation) {
                pc.addIceCandidate(IceCandidate(m.text("mid"), m.number("i")?.toInt() ?: 0, m.text("c").orEmpty()), IgnoreIce)
            }
            // The TV gets the video but can't show it.
            "plain-video" -> if (!plainVideo) {
                plainVideo = true
                failures = 0
                open()
            }
        }
    }

    private inner class PathWatcher(private val mine: Long) : Watcher() {
        override fun onIceCandidate(candidate: IceCandidate?) {
            if (candidate == null) return
            worker.run {
                if (mine == generation) tell(msg("ice", "g" to mine, "mid" to candidate.sdpMid, "i" to candidate.sdpMLineIndex, "c" to candidate.sdp))
            }
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState?) = worker.run {
            if (mine != generation) return@run
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    opened = true
                    failures = 0
                    worker.onMain { events.onPath(Path.OPEN) }
                }
                PeerConnection.PeerConnectionState.DISCONNECTED -> worker.onMain { events.onPath(Path.CONNECTING) }
                PeerConnection.PeerConnectionState.FAILED -> failed(mine)
                else -> {}
            }
        }
    }

    /** Frees the camera, the microphone and everything else. Don't use this object afterwards. */
    fun release() = worker.finish {
        shut()
        shutCamera()
        preview?.let(previewTrack::removeSink)
        previewTrack.dispose()
        videoTrack.dispose()
        audioTrack.dispose()
        videoSource.dispose()
        audioSource.dispose()
        factory.dispose()
        audioModule.release()
    }

    companion object {
        const val MAX_ZOOM = 5f
        private const val MAX_FAILURES = 2
        private const val PATH_TIMEOUT = 10_000L
    }
}

/** Zooms by cutting out the middle of each frame, which costs nothing on the graphics chip. */
internal class Zoomer : VideoProcessor {
    @Volatile var zoom = 1f
    @Volatile private var sink: VideoSink? = null

    override fun setSink(sink: VideoSink?) { this.sink = sink }
    override fun onCapturerStarted(success: Boolean) {}
    override fun onCapturerStopped() {}

    override fun onFrameCaptured(frame: VideoFrame) {
        val out = sink ?: return
        val z = zoom
        if (z <= 1.01f) return out.onFrame(frame)
        val b = frame.buffer
        val w = (b.width / z).toInt() and 1.inv()
        val h = (b.height / z).toInt() and 1.inv()
        val x = ((b.width - w) / 2) and 1.inv()
        val y = ((b.height - h) / 2) and 1.inv()
        val closer = VideoFrame(b.cropAndScale(x, y, w, h, b.width, b.height), frame.rotation, frame.timestampNs)
        out.onFrame(closer)
        closer.release()
    }
}
