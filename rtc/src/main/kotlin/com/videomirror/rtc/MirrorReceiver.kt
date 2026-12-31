package com.videomirror.rtc

import android.content.Context
import android.media.AudioAttributes
import com.videomirror.core.Msg
import com.videomirror.core.msg
import com.videomirror.core.number
import com.videomirror.core.text
import com.videomirror.core.type
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean

/** What is arriving at the TV. */
data class PictureStats(val width: Int, val height: Int, val fps: Int, val kbps: Int, val lossPercent: Int)

/**
 * The TV's side of picture and sound. It answers whichever phone is connected, shows the picture on
 * the view given to [showOn], and plays the sound.
 *
 * Call everything from the main thread. Events come back on the main thread.
 */
class MirrorReceiver(
    context: Context,
    private val graphics: Graphics,
    /** Sends a control message to the phone. */
    private val tell: (Msg) -> Unit,
    private val events: Events,
) {
    interface Events {
        /** The first frame since the last [expectPicture]. */
        fun onPicture()
        fun onStats(stats: PictureStats)
    }

    private val app = context.applicationContext
    private val worker = Worker("vm-screen")
    private val screen = Screen()

    // Everything below belongs to the worker thread.
    private lateinit var audioModule: JavaAudioDeviceModule
    private lateinit var factory: PeerConnectionFactory
    private var connection: PeerConnection? = null
    private var generation = -1L
    private var round = 0
    private val meter = Meter()

    init {
        worker.run {
            Webrtc.load(app)
            audioModule = JavaAudioDeviceModule.builder(app)
                // Play as TV sound, so that the TV remote's volume buttons work and nothing is squashed like a phone call.
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build(),
                )
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .createAudioDeviceModule()
            factory = PeerConnectionFactory.builder()
                .setOptions(Webrtc.networks)
                .setAudioDeviceModule(audioModule)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(graphics.context, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(graphics.context))
                .createPeerConnectionFactory()
        }
    }

    fun showOn(sink: VideoSink?) { screen.target = sink }

    /** Asks for [Events.onPicture] when the next frame is on the screen. */
    fun expectPicture() = screen.waiting.set(true)

    fun hear(m: Msg) = worker.run {
        when (m.type) {
            "offer" -> answer(m.number("g") ?: 0, m.text("sdp").orEmpty())
            "ice" -> if (m.number("g") == generation) {
                connection?.addIceCandidate(IceCandidate(m.text("mid"), m.number("i")?.toInt() ?: 0, m.text("c").orEmpty()), IgnoreIce)
            }
        }
    }

    private fun answer(from: Long, sdp: String) {
        shut()
        generation = from
        val mine = round
        val pc = factory.createPeerConnection(Webrtc.config(), PathWatcher(mine)) ?: return
        connection = pc
        val ignore = { _: String -> } // The phone notices that no answer comes, and tries again.
        pc.setRemoteDescription(
            Sdp(ignore) {
                worker.run {
                    if (mine != round) return@run
                    pc.createAnswer(
                        Sdp(ignore) { answer ->
                            worker.run {
                                if (mine != round || answer == null) return@run
                                pc.setLocalDescription(
                                    Sdp(ignore) {
                                        worker.run { if (mine == round) tell(msg("answer", "g" to from, "sdp" to answer.description)) }
                                    },
                                    answer,
                                )
                            }
                        },
                        MediaConstraints(),
                    )
                }
            },
            SessionDescription(SessionDescription.Type.OFFER, sdp),
        )
        worker.later(STATS_EVERY) { measure(mine) }
    }

    /** Stops picture and sound, for example because the phone left. */
    fun stop() = worker.run(::shut)

    private fun shut() {
        round++
        generation = -1
        meter.reset()
        connection?.dispose()
        connection = null
    }

    private fun measure(mine: Int) {
        val pc = connection
        if (mine != round || pc == null) return
        pc.getStats { report ->
            worker.run {
                if (mine != round) return@run
                meter.read(report)?.let { s -> worker.onMain { events.onStats(s) } }
                if (meter.isStuck) {
                    meter.reset()
                    tell(msg("plain-video"))
                }
            }
        }
        worker.later(STATS_EVERY) { measure(mine) }
    }

    private inner class PathWatcher(private val mine: Int) : Watcher() {
        override fun onIceCandidate(candidate: IceCandidate?) {
            if (candidate == null) return
            worker.run {
                if (mine == round) tell(msg("ice", "g" to generation, "mid" to candidate.sdpMid, "i" to candidate.sdpMLineIndex, "c" to candidate.sdp))
            }
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            (transceiver?.receiver?.track() as? VideoTrack)?.addSink(screen)
        }
    }

    fun release() {
        screen.target = null
        worker.finish {
            shut()
            factory.dispose()
            audioModule.release()
        }
    }

    /** Passes frames on to the view, and notices the first one. */
    private inner class Screen : VideoSink {
        @Volatile var target: VideoSink? = null
        val waiting = AtomicBoolean(false)

        override fun onFrame(frame: VideoFrame) {
            val out = target ?: return
            out.onFrame(frame)
            if (waiting.compareAndSet(true, false)) worker.onMain(events::onPicture)
        }
    }

    private companion object {
        const val STATS_EVERY = 1_000L
    }
}

/** Turns WebRTC's running totals into numbers for the last second. */
internal class Meter {
    private var time = 0.0
    private var bytes = 0L
    private var decoded = 0L
    private var received = 0L
    private var lost = 0L
    private var packets = 0L
    private var stuckFor = 0

    /** Video has been arriving for a while, but none of it can be shown. */
    val isStuck get() = stuckFor >= STUCK_AFTER

    fun reset() {
        time = 0.0
        bytes = 0; decoded = 0; received = 0; lost = 0; packets = 0
        stuckFor = 0
    }

    fun read(report: RTCStatsReport): PictureStats? {
        val video = report.statsMap.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "video" } ?: return null
        return read(video.timestampUs, video.members)
    }

    fun read(nowUs: Double, m: Map<String, Any?>): PictureStats? {
        fun total(key: String) = (m[key] as? Number)?.toLong() ?: 0
        val seconds = (nowUs - time) / 1e6
        val first = time == 0.0
        val newBytes = total("bytesReceived") - bytes
        val newDecoded = total("framesDecoded") - decoded
        val newReceived = total("framesReceived") - received
        val newLost = (total("packetsLost") - lost).coerceAtLeast(0)
        val newPackets = total("packetsReceived") - packets
        time = nowUs
        bytes += newBytes; decoded += newDecoded; received += newReceived; lost = total("packetsLost"); packets += newPackets
        stuckFor = if (newReceived > 5 && newDecoded == 0L) stuckFor + 1 else 0
        if (first || seconds <= 0) return null
        return PictureStats(
            width = total("frameWidth").toInt(),
            height = total("frameHeight").toInt(),
            fps = Math.round(newDecoded / seconds).toInt(),
            kbps = Math.round(newBytes * 8 / 1000 / seconds).toInt(),
            lossPercent = if (newPackets + newLost > 0) (100 * newLost / (newPackets + newLost)).toInt() else 0,
        )
    }

    private companion object {
        const val STUCK_AFTER = 4
    }
}
