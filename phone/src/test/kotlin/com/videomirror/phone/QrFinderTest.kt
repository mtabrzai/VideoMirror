package com.videomirror.phone

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.videomirror.core.PairLink
import com.videomirror.core.TvAddress
import org.junit.Assert.assertEquals
import org.junit.Test
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.Random

/** Shows camera frames with a TV's QR code to the part that reads it. */
class QrFinderTest {
    private val link = PairLink(TvAddress("192.168.1.20"), "BCDF")

    /** A dark room with a TV in it, as grey values. [square] is the size of one QR square in camera pixels. */
    private fun room(text: String, square: Double, left: Int = 700, top: Int = 300, noise: Int = 6): Grey {
        val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 3)
        val qr = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
        val random = Random(1)
        // Camera chips often pad each row, so the padding gets junk that must be skipped.
        val stride = WIDTH + 64
        val grey = ByteArray(stride * HEIGHT) { i ->
            val x = i % stride
            val y = i / stride
            val u = Math.floor((x - left) / square).toInt()
            val v = Math.floor((y - top) / square).toInt()
            val light = when {
                x >= WIDTH -> random.nextInt(256)
                u in 0 until qr.width && v in 0 until qr.height -> if (qr[u, v]) 25 else 225
                else -> 45
            }
            (light + random.nextInt(2 * noise + 1) - noise).coerceIn(0, 255).toByte()
        }
        return Grey(grey, stride)
    }

    private class Grey(grey: ByteArray, private val stride: Int) : VideoFrame.I420Buffer {
        private val y = ByteBuffer.allocateDirect(grey.size).apply { put(grey); rewind() }
        var held = 1
        override fun getWidth() = WIDTH
        override fun getHeight() = HEIGHT
        override fun getDataY(): ByteBuffer = y.slice()
        override fun getStrideY() = stride
        override fun getDataU(): ByteBuffer = throw AssertionError("colors aren't needed")
        override fun getDataV(): ByteBuffer = throw AssertionError("colors aren't needed")
        override fun getStrideU() = 0
        override fun getStrideV() = 0
        override fun toI420(): VideoFrame.I420Buffer { held++; return this }
        override fun retain() { held++ }
        override fun release() { held-- }
        override fun cropAndScale(x: Int, y: Int, w: Int, h: Int, sw: Int, sh: Int) = throw AssertionError()
    }

    private fun read(vararg frames: Grey, wait: Long = 160): List<PairLink> {
        val found = ArrayList<PairLink>()
        val finder = QrFinder { found += it }
        for (f in frames) {
            finder.onFrame(VideoFrame(f, 90, 0))
            Thread.sleep(wait)
            assertEquals("every frame has to be given back, or the camera stops", 1, f.held)
        }
        return found
    }

    @Test fun `reads the code up close and from the couch`() {
        assertEquals(listOf(link), read(room(link.toString(), square = 12.0)))
        assertEquals(listOf(link), read(room(link.toString(), square = 3.0)))
    }

    @Test fun `reports a TV once, however long the camera looks at it`() {
        val frame = room(link.toString(), square = 8.0)
        assertEquals(listOf(link), read(frame, frame, frame))
    }

    @Test fun `ignores rooms without a code, and other codes`() {
        assertEquals(emptyList<PairLink>(), read(room("https://example.com/menu", square = 8.0), room("VIDEOMIRROR://8.8.8.8/BCDF", square = 8.0)))
    }

    private companion object {
        const val WIDTH = 1920
        const val HEIGHT = 1080
    }
}
