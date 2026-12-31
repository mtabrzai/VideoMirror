package com.videomirror.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class JsonTest {
    @Test fun `what goes in comes out`() {
        val m = msg("offer", "sdp" to "v=0\r\na=\"x\"\\ \u2028 é 😀 \u0001", "n" to 42, "big" to 9_007_199_254_740_993L, "on" to true, "none" to null, "list" to listOf(1L, "two", false))
        val back = Json.parseObject(Json.write(m))
        assertEquals("offer", back.type)
        assertEquals(m["sdp"], back.text("sdp"))
        assertEquals(42L, back.number("n"))
        assertEquals(9_007_199_254_740_993L, back.number("big"))
        assertTrue(back.flag("on"))
        assertTrue(back.containsKey("none"))
        assertEquals(listOf(1L, "two", false), back["list"])
    }

    @Test fun `reads ordinary JSON`() {
        val m = Json.parseObject(""" { "a" : [ ] , "b" : { "c" : -1.5e2 }, "d":"\u00e9\/\n" } """)
        assertEquals(emptyList<Any>(), m["a"])
        assertEquals(-150.0, (m["b"] as Map<*, *>)["c"])
        assertEquals("é/\n", m["d"])
    }

    @Test fun `rejects anything broken`() {
        for (bad in listOf("", "{", "{}x", "{\"a\"}", "{\"a\":}", "[1,]", "{\"a\":1,}", "\"\u0001\"", "\"\\x\"", "\"\\u12\"", "\"\\u+123\"", "01", "nul", "-", "{a:1}", "[".repeat(50), "\"abc")) {
            try { Json.parse(bad); fail("accepted: $bad") } catch (_: JsonException) { }
        }
    }
}

class SmallThingsTest {
    @Test fun `hex round trip, and bad hex is refused`() {
        val bytes = ByteArray(256) { it.toByte() }
        assertArrayEquals(bytes, bytes.toHex().hexToBytes())
        assertNull("abc".hexToBytes())
        assertNull("zz".hexToBytes())
        assertNull("٠٠".hexToBytes()?.takeIf { it.isEmpty() })
        assertNull("00".repeat(5000).hexToBytes())
    }

    @Test fun `room codes are four clear letters`() {
        val codes = List(2_000) { RoomCode.create() }
        assertTrue(codes.all(RoomCode::isValid))
        assertTrue("codes should differ", codes.toSet().size > 1_900)
        assertTrue(RoomCode.LETTERS.none { it in "AEIOUY" })
        assertEquals("BCDF", RoomCode.clean(" b-c d1f9x"))
        assertFalse(RoomCode.isValid("ABCD"))
        assertFalse(RoomCode.isValid("BCD"))
    }

    @Test fun `names from other devices are made safe to show`() {
        assertEquals("Ana's Pixel", Peer.cleanName("  Ana's \n\t Pixel ", "x"))
        assertEquals("Phone", Peer.cleanName("\u202E\u0000 ", "Phone"))
        assertEquals("Phone", Peer.cleanName(null, "Phone"))
        val long = Peer.cleanName("a".repeat(59) + "😀😀", "x")
        assertEquals("a".repeat(59), long)
    }

    @Test fun `pair links only lead to the home network`() {
        val link = PairLink(TvAddress("192.168.1.20"), "BCDF")
        assertEquals("VIDEOMIRROR://192.168.1.20/BCDF", link.toString())
        assertEquals(link, PairLink.parse(link.toString()))
        assertEquals("other camera apps may change the case", link, PairLink.parse("videomirror://192.168.1.20/bcdf"))
        val other = PairLink(TvAddress("10.0.0.7", 9000), "XVZW")
        assertEquals(other, PairLink.parse(other.toString()))
        for (bad in listOf(
            "https://example.com", "videomirror://", "videomirror://8.8.8.8/BCDF", "videomirror://evil.example/BCDF",
            "videomirror://192.168.1.20:0/BCDF", "videomirror://192.168.1.20:99999/BCDF", "videomirror://192.168.1.20/AAAA",
            "videomirror://192.168.1.20", "videomirror://192.168.1.999/BCDF", "videomirror://192.168.1.20/BCDF?x=1",
        )) assertNull(bad, PairLink.parse(bad))
    }

    @Test fun `typed addresses`() {
        assertEquals(TvAddress("192.168.1.20", Wire.PORT), parseTypedAddress(" 192.168.1.20 "))
        assertEquals(TvAddress("192.168.1.20", 9000), parseTypedAddress("http://192.168.1.20:9000/"))
        assertNull(parseTypedAddress("192.168.1"))
        assertNull(parseTypedAddress("192.168.1.20:abc"))
        assertNull(parseTypedAddress("8.8.8.8"))
        assertNull(parseTypedAddress(""))
        assertEquals("192.168.1.20", TvAddress("192.168.1.20").toString())
        assertEquals("192.168.1.20:9000", TvAddress("192.168.1.20", 9000).toString())
    }

    @Test fun `the TV shows its Wi-Fi address, not a VPN or mobile one`() {
        val order = listOf("rmnet0", "tun0", "wlan0", "eth0", "p2p-wlan0-0", "swlan0").filter { LocalAddress.rank(it) >= 0 }.sortedBy(LocalAddress::rank)
        assertEquals(listOf("wlan0", "eth0", "swlan0"), order)
    }

    @Test fun `guessing codes gets slower and slower`() {
        var now = 0L
        val guard = CodeGuard { now }
        val waits = List(8) {
            repeat(CodeGuard.TRIES - 1) { assertFalse(guard.failed()) }
            assertEquals(0, guard.waitSeconds())
            assertTrue("the code must change", guard.failed())
            guard.waitSeconds().also { now += it * 1000L; assertEquals(0, guard.waitSeconds()) }
        }
        assertEquals(listOf(10, 20, 40, 80, 160, 300, 300, 300), waits)
        guard.succeeded()
        repeat(CodeGuard.TRIES) { guard.failed() }
        assertEquals(10, guard.waitSeconds())
    }

    @Test fun `sealed messages can't be read, changed, replayed or reordered`() {
        val key = ByteArray(32) { it.toByte() }
        val seal = Sealer(key, javax.crypto.Cipher.ENCRYPT_MODE)
        val one = seal.apply("one".toByteArray())
        val two = seal.apply("two".toByteArray())
        assertFalse(String(one, Charsets.ISO_8859_1).contains("one"))
        fun open(vararg messages: ByteArray): Boolean {
            val o = Sealer(key, javax.crypto.Cipher.DECRYPT_MODE)
            return try { messages.forEach(o::apply); true } catch (_: java.security.GeneralSecurityException) { false }
        }
        assertTrue(open(one, two))
        assertFalse(open(two, one))
        assertFalse(open(one, one))
        assertFalse(open(one.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }))
    }

    @Test fun `transcripts can't be shifted between fields`() {
        assertNotEquals(transcript("ab".toByteArray(), "c".toByteArray()).toHex(), transcript("a".toByteArray(), "bc".toByteArray()).toHex())
    }

    /** RFC 5869, test case 1, cut to the one block that the app uses. */
    @Test fun `key derivation follows HKDF`() {
        val prk = hmac("000102030405060708090a0b0c".hexToBytes()!!, "0b".repeat(22).hexToBytes()!!)
        assertEquals("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5", prk.toHex())
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf", hmac(prk, "f0f1f2f3f4f5f6f7f8f9".hexToBytes()!!, byteArrayOf(1)).toHex())
    }
}
