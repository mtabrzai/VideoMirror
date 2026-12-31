package com.videomirror.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.SecureRandom

class SrpTest {
    private fun hex(s: String) = BigInteger(s, 16)

    /** The published test values in RFC 5054, appendix B. */
    @Test fun `matches the standard`() {
        val group = SrpGroup(
            hex(
                "EEAF0AB9ADB38DD69C33F80AFA8FC5E86072618775FF3C0B9EA2314C9C256576D674DF7496EA81D3383B4813D692C6E0" +
                    "E0D5D8E250B98BE48E495C1D6089DAD15DC7D7B46154D6B6CE8EF4AD69B15D4982559B297BCF1885C529F566660E57EC" +
                    "68EDBC3C05726CC02FD4CBF4976EAA9AFD5138FE8376435B9FC61D2FC0EB06E3",
            ),
            BigInteger.TWO,
        )
        val math = SrpMath(group, "SHA-1")
        val salt = "beb25379d1a8581eb5a727673a2441ee".hexToBytes()!!
        assertEquals(hex("7556AA045AEF2CDD07ABAF0F665C3E818913186F"), math.k)
        assertEquals(hex("94B7555AABE9127CC58CCF4993DB6CF84D16C124"), math.x(salt, "alice", "password123"))

        val phone = SrpPhone(math, "alice", "password123", hex("60975527035CF2AD1989806F0407210BC81EDC04E2762A56AFD529DDDA2D4393"))
        val tv = SrpTv(math, "alice", "password123", salt, hex("E487CB59D31AC550471E81F00F6928E01DDA08E974A004F49E61F5D105284D20"))
        assertTrue(phone.public.toString(16).uppercase().startsWith("61D5E490F6F1B79547B0704C436F523DD0E560F0C64115BB"))
        assertTrue(tv.public.toString(16).uppercase().startsWith("BD0C61512C692C0CB6D041FA01BB152D4916A1E77AF46AE1"))
        assertEquals(hex("CE38B9593487DA98554ED47D70A7AE5F462EF019"), math.u(phone.public, tv.public))
        val secret = hex(
            "B0DC82BABCF30674AE450C0287745E7990A3381F63B387AAF271A10D233861E359B48220F7C4693C9AE12B0A6F67809F" +
                "0876E2D013800D6C41BB59B6D5979B5C00A172B4A2A5903A0BDCAF8A709585EB2AFAFA8F3499B200210DCC1F10EB3394" +
                "3CD67FC88A2F39A4BE5BEC4EC0A3212DC346D7E474B29EDE8A469FFECA686E5A",
        )
        assertEquals(secret, phone.premaster(salt, tv.public))
        assertEquals(secret, tv.premaster(phone.public))
    }

    @Test fun `the group is a safe prime`() {
        val n = SrpGroup.STANDARD.prime
        assertEquals(3072, n.bitLength())
        assertTrue(n.isProbablePrime(50))
        assertTrue(n.shiftRight(1).isProbablePrime(50))
    }

    private val random = SecureRandom()

    @Test fun `the right code gives both sides the same key and proof`() {
        val phone = SrpPhone("vm", "BCDF", random)
        val tv = SrpTv("vm", "BCDF", random)
        val m2 = tv.check(phone.public, phone.answer(tv.salt, tv.public)!!)
        assertNotNull(m2)
        assertTrue(phone.tvIsGenuine(m2!!))
        assertArrayEquals(phone.key, tv.key)
    }

    @Test fun `a wrong code fails`() {
        val phone = SrpPhone("vm", "BCDG", random)
        val tv = SrpTv("vm", "BCDF", random)
        assertNull(tv.check(phone.public, phone.answer(tv.salt, tv.public)!!))
    }

    @Test fun `trick values are refused`() {
        val n = SrpGroup.STANDARD.prime
        for (bad in listOf(BigInteger.ZERO, n, n.multiply(BigInteger.TWO))) {
            val phone = SrpPhone("vm", "BCDF", random)
            val tv = SrpTv("vm", "BCDF", random)
            assertNull(phone.answer(tv.salt, bad))
            // With A = 0 the shared secret would be 0 whatever the code is.
            val m1 = SrpMath(SrpGroup.STANDARD).run { proofOfPhone("vm", tv.salt, bad.mod(n), tv.public, key(BigInteger.ZERO)) }
            assertNull(tv.check(bad, m1))
        }
    }
}
