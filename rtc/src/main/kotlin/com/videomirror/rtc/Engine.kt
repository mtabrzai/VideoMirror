package com.videomirror.rtc

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import org.webrtc.AddIceObserver
import org.webrtc.CandidatePairChangeEvent
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The stream id that ties picture and sound together, so the TV keeps them in step. */
internal const val STREAM = "videomirror"

internal object Webrtc {
    private var ready = false

    @Synchronized
    fun load(context: Context) {
        if (ready) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions(),
        )
        ready = true
        org.webrtc.Logging.enableLogToDebugOutput(org.webrtc.Logging.Severity.LS_INFO) // TEMPORARY
    }

    /** Picture and sound stay on the home network: never over mobile data or a VPN. */
    val networks = PeerConnectionFactory.Options().apply {
        networkIgnoreMask = PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR or
            PeerConnectionFactory.Options.ADAPTER_TYPE_VPN or
            PeerConnectionFactory.Options.ADAPTER_TYPE_LOOPBACK
    }

    /** Phone and TV talk directly, so there are no outside servers. */
    fun config() = PeerConnection.RTCConfiguration(emptyList()).apply {
        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
    }
}

/** What this device's video chip can do. */
object VideoChip {
    fun canEncode(width: Int, height: Int, fps: Int) = supports(encoder = true, width, height, fps)

    fun canDecode(width: Int, height: Int, fps: Int) = supports(encoder = false, width, height, fps)

    private fun supports(encoder: Boolean, width: Int, height: Int, fps: Int): Boolean = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder == encoder && isHardware(info) && info.supportedTypes.any { it.equals(H264, ignoreCase = true) } &&
                info.getCapabilitiesForType(H264).videoCapabilities?.areSizeAndRateSupported(width, height, fps.toDouble()) == true
        }
    } catch (_: RuntimeException) {
        false // Some devices list codecs that they then can't describe.
    }

    private fun isHardware(info: MediaCodecInfo) =
        if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
        else !info.name.startsWith("OMX.google.") && !info.name.startsWith("c2.android.")

    private const val H264 = "video/avc"
}

/** One thread for all calls into WebRTC, so the app's main thread never waits for it. */
internal class Worker(name: String) {
    private val thread = HandlerThread(name).apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var over = false

    fun run(work: () -> Unit) { if (!over) handler.post(work) }
    fun later(ms: Long, work: () -> Unit) { if (!over) handler.postDelayed(work, ms) }
    fun onMain(work: () -> Unit) { main.post { if (!over) work() } }

    /** Runs [last], then ends the thread. Waits for it, but not for ever, so that the camera is free again afterwards. */
    fun finish(last: () -> Unit) {
        if (over) return
        over = true
        val done = CountDownLatch(1)
        handler.post {
            try { last() } finally { done.countDown() }
        }
        thread.quitSafely()
        done.await(3, TimeUnit.SECONDS)
    }
}

/** The events that matter here. WebRTC has many more. */
internal abstract class Watcher : PeerConnection.Observer {
    override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
    override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent?) {}
    override fun onAddStream(stream: MediaStream?) {}
    override fun onRemoveStream(stream: MediaStream?) {}
    override fun onDataChannel(channel: DataChannel?) {}
    override fun onRenegotiationNeeded() {}
    override fun onTrack(transceiver: RtpTransceiver?) {}
}

internal class Sdp(private val failed: (String) -> Unit, private val done: (SessionDescription?) -> Unit) : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription?) = done(sdp)
    override fun onSetSuccess() = done(null)
    override fun onCreateFailure(error: String?) = failed(error.orEmpty())
    override fun onSetFailure(error: String?) = failed(error.orEmpty())
}

internal object IgnoreIce : AddIceObserver {
    override fun onAddSuccess() {}
    override fun onAddFailure(error: String?) {}
}

/** The graphics context that cameras, video chips and views share, so frames never leave the graphics chip. */
class Graphics {
    private val egl = EglBase.create()
    val context: EglBase.Context get() = egl.eglBaseContext
    fun release() = egl.release()
}
