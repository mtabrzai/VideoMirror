package com.videomirror.rtc

import android.Manifest
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.videomirror.core.KnownTvs
import com.videomirror.core.LinkState
import com.videomirror.core.Msg
import com.videomirror.core.Peer
import com.videomirror.core.PhoneClient
import com.videomirror.core.Seat
import com.videomirror.core.TrustedPhones
import com.videomirror.core.TvAddress
import com.videomirror.core.TvServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.PeerConnection
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The real thing, end to end on one device: camera → video chip → encrypted path → decoder, with the
 * real pairing in between. Only the screen is replaced, by something that counts frames.
 */
@RunWith(AndroidJUnit4::class)
class StreamTest {
    @get:Rule val allowed: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var graphics: Graphics
    private lateinit var sender: CameraSender
    private lateinit var receiver: MirrorReceiver
    private lateinit var server: TvServer
    private lateinit var client: PhoneClient

    @Volatile private var code: String? = null
    @Volatile private var seat: Seat = Seat.Empty
    @Volatile private var link: LinkState = LinkState.Off
    @Volatile private var path: CameraSender.Path? = null
    @Volatile private var frontShown: Boolean? = null
    @Volatile private var trouble: CameraSender.Trouble? = null
    @Volatile private var microphoneAllowed = true
    @Volatile private var pictures = 0
    @Volatile private var stats: PictureStats? = null
    private val tvFrames = Counter()
    private val previewFrames = Counter()

    private class Counter : VideoSink {
        val count = AtomicInteger()
        @Volatile var width = 0
        @Volatile var height = 0
        override fun onFrame(frame: VideoFrame) {
            width = frame.rotatedWidth
            height = frame.rotatedHeight
            count.incrementAndGet()
        }
    }

    private val phones = object : TrustedPhones {
        val map = ConcurrentHashMap<String, ByteArray>()
        override fun token(phoneId: String) = map[phoneId]
        override fun trust(phone: Peer, token: ByteArray) { map[phone.id] = token }
        override fun forgetAll() = map.clear()
    }
    private val tvs = object : KnownTvs {
        val map = ConcurrentHashMap<String, ByteArray>()
        override fun token(tvId: String) = map[tvId]
        override fun remember(tv: Peer, token: ByteArray) { map[tv.id] = token }
    }

    private fun await(what: String, seconds: Int = 30, ok: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!ok()) {
            if (System.nanoTime() > end) throw AssertionError("timed out waiting for $what (link=$link seat=$seat path=$path trouble=$trouble tv=${tvFrames.count} preview=${previewFrames.count} stats=$stats)")
            Thread.sleep(20)
        }
    }

    @Before fun start() {
        graphics = Graphics()
        sender = CameraSender(app, graphics, tell = { client.send(it) }, events = object : CameraSender.Events {
            override fun onCamera(front: Boolean) { frontShown = front }
            override fun onCameraTrouble(trouble: CameraSender.Trouble) { this@StreamTest.trouble = trouble }
            override fun onPath(state: CameraSender.Path) { path = state }
        }, mayUseMicrophone = { microphoneAllowed })
        receiver = MirrorReceiver(app, graphics, tell = { server.send(it) }, events = object : MirrorReceiver.Events {
            override fun onPicture() { pictures++ }
            override fun onStats(stats: PictureStats) { this@StreamTest.stats = stats }
        })
        receiver.showOn(tvFrames)
        sender.showOn(previewFrames)
        server = TvServer(Peer("tvtest0000000001", "Test TV"), phones, object : TvServer.Events {
            override fun onListening(port: Int) {}
            override fun onCode(code: String) { this@StreamTest.code = code }
            override fun onSeat(seat: Seat) { this@StreamTest.seat = seat }
            override fun onMessage(m: Msg) { receiver.hear(m) }
        })
        server.start(0)
        client = PhoneClient(Peer("phonetest0000001", "Test phone"), tvs, object : PhoneClient.Events {
            override fun onLink(state: LinkState) {
                link = state
                if (state is LinkState.On) main.post { sender.connect() }
            }
            override fun onMessage(m: Msg) { sender.hear(m) }
        })
        await("the code") { code != null }
    }

    @After fun stop() {
        client.release()
        server.stop()
        sender.release()
        receiver.release()
        graphics.release()
    }

    private fun pair() {
        client.connect(TvAddress("127.0.0.1", server.port), code)
        await("pairing") { link is LinkState.On && seat is Seat.Taken }
    }

    @Test fun cameraReachesTheTvAndOnlyWhenLive() {
        sender.openCamera(useFront = true, Quality.HD)
        await("the preview") { previewFrames.count.get() > 5 }
        assertEquals(true, frontShown)
        pair()
        await("the path") { path == CameraSender.Path.OPEN }
        Thread.sleep(1_500)
        assertEquals("nothing may leave the phone before Start", 0, tvFrames.count.get())

        receiver.expectPicture()
        sender.setLive(live = true, mic = true)
        await("the picture on the TV") { tvFrames.count.get() > 30 }
        await("the first-picture event") { pictures == 1 }
        assertTrue("picture size ${tvFrames.width}x${tvFrames.height}", tvFrames.width > 0 && tvFrames.height > 0)
        await("numbers") { (stats?.fps ?: 0) > 0 }

        // Quick switching, both ways, without losing the TV.
        if (sender.hasBothCameras()) for (front in listOf(false, true)) {
            sender.switchCamera()
            await("camera front=$front") { frontShown == front }
            val before = tvFrames.count.get()
            await("the picture after switching") { tvFrames.count.get() > before + 15 }
        }

        // Zoom changes the picture, not its size.
        sender.zoom = 3f
        val zoomed = tvFrames.count.get()
        await("the zoomed picture") { tvFrames.count.get() > zoomed + 15 }

        sender.setLive(live = false, mic = false)
        Thread.sleep(1_000)
        val stopped = tvFrames.count.get()
        Thread.sleep(1_500)
        assertEquals("the picture must stop", stopped, tvFrames.count.get())
        val preview = previewFrames.count.get()
        await("the preview to carry on") { previewFrames.count.get() > preview + 5 }

        // And on again, with no new connection.
        receiver.expectPicture()
        sender.setLive(live = true, mic = false)
        await("the picture again") { pictures == 2 }
        assertEquals(null, trouble)
    }

    /** Sound that arrived at the TV. */
    private class Sound(val packets: Long, val secondsPlayed: Double)

    private inline fun <reified T> MirrorReceiver.part(name: String) =
        MirrorReceiver::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as T

    /** Null while there's no connection, for example when a new one is about to take over. */
    private fun sound(): Sound? {
        val answer = CompletableFuture<Sound?>()
        // On the receiver's own thread, so that the connection can't go away in the middle.
        receiver.part<Worker>("worker").run {
            val pc = receiver.part<PeerConnection?>("connection") ?: return@run answer.complete(null).let {}
            pc.getStats { report ->
                val streams = report.statsMap.values.filter { it.type == "inbound-rtp" && it.members["kind"] == "audio" }.map { it.members }
                answer.complete(
                    Sound(
                        streams.sumOf { (it["packetsReceived"] as Number).toLong() },
                        streams.sumOf { (it["totalSamplesDuration"] as? Number)?.toDouble() ?: 0.0 },
                    ),
                )
            }
        }
        return runCatching { answer.get(3, TimeUnit.SECONDS) }.getOrNull()
    }

    private fun awaitSound() = await("sound that plays on the TV") { sound()?.let { it.packets > 50 && it.secondsPlayed > 1 } == true }

    private val microphoneIsOpen get() = app.getSystemService(AudioManager::class.java).activeRecordingConfigurations.isNotEmpty()

    @Test fun theMicrophoneIsOpenOnlyWhileTheSoundIsOn() {
        sender.openCamera(useFront = true, Quality.HD)
        pair()
        await("the path") { path == CameraSender.Path.OPEN }
        Thread.sleep(1_000)
        assertFalse("the microphone must be off until Start", microphoneIsOpen)

        sender.setLive(live = true, mic = false)
        await("the picture") { tvFrames.count.get() > 15 }
        Thread.sleep(1_000)
        assertFalse("the microphone must be off while the sound is", microphoneIsOpen)
        assertEquals("nothing may be sent of it", 0L, sound()!!.packets)

        sender.setLive(live = true, mic = true)
        awaitSound()
        assertTrue("the microphone must be on", microphoneIsOpen)

        sender.setLive(live = true, mic = false)
        await("the microphone to go off") { !microphoneIsOpen }
        Thread.sleep(1_000)
        val stopped = sound()!!.packets
        val frames = tvFrames.count.get()
        Thread.sleep(1_500)
        assertEquals("the sound must stop", stopped, sound()!!.packets)
        assertTrue("the picture must carry on", tvFrames.count.get() > frames)
    }

    @Test fun soundWorksWhenTheMicrophoneIsAllowedAfterConnecting() {
        microphoneAllowed = false
        sender.openCamera(useFront = true, Quality.HD)
        pair()
        await("the path") { path == CameraSender.Path.OPEN }
        // Start without sound first, and then with it.
        sender.setLive(live = true, mic = false)
        await("the picture") { tvFrames.count.get() > 15 }
        assertEquals(0L, sound()!!.packets)

        microphoneAllowed = true
        sender.setLive(live = true, mic = true)
        awaitSound()
        val frames = tvFrames.count.get()
        await("the picture next to it") { tvFrames.count.get() > frames + 15 }
    }

    @Test fun pictureComesBackAfterTheLinkIsMadeAgain() {
        sender.openCamera(useFront = false, Quality.HD)
        pair()
        sender.setLive(live = true, mic = true)
        await("the picture") { tvFrames.count.get() > 15 }
        // The TV drops everything, as it does when it loses the phone.
        client.disconnect()
        await("the seat to be free") { seat == Seat.Empty }
        main.post { receiver.stop() }
        Thread.sleep(500)
        val before = tvFrames.count.get()
        client.connect((link as? LinkState.On)?.tv ?: TvAddress("127.0.0.1", server.port, Peer("tvtest0000000001", "Test TV")))
        await("the picture after coming back without a code") { tvFrames.count.get() > before + 15 }
        awaitSound()
    }

    @Test fun pictureQualityCanChangeWhileLive() {
        sender.openCamera(useFront = true, Quality.HD)
        pair()
        sender.setLive(live = true, mic = false)
        await("the picture") { tvFrames.count.get() > 15 }
        for (quality in listOf(Quality.LIGHT, Quality.FULL_HD, Quality.HD)) {
            sender.setQuality(quality)
            val before = tvFrames.count.get()
            await("the picture in $quality") { tvFrames.count.get() > before + 15 }
        }
        assertEquals(null, trouble)
    }

    @Test fun plainVideoFallbackWorks() {
        sender.openCamera(useFront = true, Quality.HD)
        pair()
        sender.setLive(live = true, mic = false)
        await("the picture") { tvFrames.count.get() > 10 }
        path = null
        sender.hear(mapOf("t" to "plain-video"))
        await("a new path") { path == CameraSender.Path.OPEN }
        val before = tvFrames.count.get()
        await("the picture in the fallback format") { tvFrames.count.get() > before + 15 }
    }

    @Test fun releasingEarlyIsSafe() {
        repeat(3) {
            val g = Graphics()
            val s = CameraSender(app, g, tell = {}, events = object : CameraSender.Events {
                override fun onCamera(front: Boolean) {}
                override fun onCameraTrouble(trouble: CameraSender.Trouble) {}
                override fun onPath(state: CameraSender.Path) {}
            })
            s.openCamera(true, Quality.HD)
            Thread.sleep(it * 150L)
            s.release()
            g.release()
        }
        // The camera has to be free again afterwards.
        sender.openCamera(useFront = true, Quality.HD)
        await("the preview") { previewFrames.count.get() > 5 }
        assertNotNull(frontShown)
    }
}
