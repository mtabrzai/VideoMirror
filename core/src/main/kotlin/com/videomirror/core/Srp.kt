package com.videomirror.core

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SRP-6a (RFC 5054): both sides prove they know the room code without ever sending it, or anything
 * that would let an eavesdropper work it out afterwards. A stranger gets one guess per connection,
 * and [CodeGuard] limits those. It also gives both sides a strong shared key.
 */
class SrpGroup(val prime: BigInteger, val generator: BigInteger) {
    internal val bytes = (prime.bitLength() + 7) / 8

    companion object {
        /** The 3072-bit group from RFC 5054, appendix A. */
        val STANDARD = SrpGroup(
            BigInteger(
                "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
                "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
                "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05" +
                "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB" +
                "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
                "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
                "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33" +
                "A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
                "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864" +
                "D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E2" +
                "08E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
                16,
            ),
            BigInteger.valueOf(5),
        )
    }
}

internal class SrpMath(val group: SrpGroup, private val hash: String = "SHA-256") {
    val k: BigInteger = number(pad(group.prime), pad(group.generator))

    fun h(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance(hash).run { parts.forEach(::update); digest() }

    private fun number(vararg parts: ByteArray) = BigInteger(1, h(*parts))

    /** Big-endian, padded to the size of the prime. */
    fun pad(n: BigInteger): ByteArray {
        val raw = n.toByteArray()
        val out = ByteArray(group.bytes)
        val skip = if (raw.size > out.size) raw.size - out.size else 0
        raw.copyInto(out, out.size - (raw.size - skip), skip)
        return out
    }

    fun x(salt: ByteArray, user: String, secret: String) = number(salt, h("$user:$secret".toByteArray()))

    fun u(a: BigInteger, b: BigInteger) = number(pad(a), pad(b))

    fun verifier(x: BigInteger): BigInteger = group.generator.modPow(x, group.prime)

    fun key(s: BigInteger) = h(pad(s))

    fun proofOfPhone(user: String, salt: ByteArray, a: BigInteger, b: BigInteger, key: ByteArray): ByteArray {
        val hn = h(pad(group.prime))
        val hg = h(pad(group.generator))
        val mixed = ByteArray(hn.size) { (hn[it].toInt() xor hg[it].toInt()).toByte() }
        return h(mixed, h(user.toByteArray()), salt, pad(a), pad(b), key)
    }

    fun proofOfTv(a: BigInteger, m1: ByteArray, key: ByteArray) = h(pad(a), m1, key)

    fun valid(n: BigInteger) = n.signum() > 0 && n < group.prime
}

internal class SrpPhone(
    private val math: SrpMath,
    private val user: String,
    private val secret: String,
    private val privateKey: BigInteger,
) {
    constructor(user: String, secret: String, random: SecureRandom) :
        this(SrpMath(SrpGroup.STANDARD), user, secret, BigInteger(256, random).setBit(255))

    val public: BigInteger = math.group.generator.modPow(privateKey, math.group.prime)
    lateinit var key: ByteArray
        private set
    private var m1 = ByteArray(0)

    internal fun premaster(salt: ByteArray, b: BigInteger): BigInteger {
        val n = math.group.prime
        val x = math.x(salt, user, secret)
        val u = math.u(public, b)
        return b.subtract(math.k.multiply(math.verifier(x))).mod(n).modPow(privateKey.add(u.multiply(x)), n)
    }

    /** Null means the TV's half is malformed. */
    fun answer(salt: ByteArray, b: BigInteger): ByteArray? {
        if (!math.valid(b) || math.u(public, b).signum() == 0) return null
        key = math.key(premaster(salt, b))
        m1 = math.proofOfPhone(user, salt, public, b, key)
        return m1
    }

    fun tvIsGenuine(m2: ByteArray) = MessageDigest.isEqual(m2, math.proofOfTv(public, m1, key))
}

internal class SrpTv(
    private val math: SrpMath,
    private val user: String,
    secret: String,
    val salt: ByteArray,
    private val privateKey: BigInteger,
) {
    constructor(user: String, secret: String, random: SecureRandom) : this(
        SrpMath(SrpGroup.STANDARD), user, secret,
        ByteArray(16).also(random::nextBytes), BigInteger(256, random).setBit(255),
    )

    private val v = math.verifier(math.x(salt, user, secret))
    val public: BigInteger =
        math.k.multiply(v).add(math.group.generator.modPow(privateKey, math.group.prime)).mod(math.group.prime)
    lateinit var key: ByteArray
        private set

    internal fun premaster(a: BigInteger): BigInteger {
        val n = math.group.prime
        return a.multiply(v.modPow(math.u(a, public), n)).mod(n).modPow(privateKey, n)
    }

    /** Returns the TV's own proof if the phone knows the code, or null if it doesn't. */
    fun check(a: BigInteger, m1: ByteArray): ByteArray? {
        if (!math.valid(a) || math.u(a, public).signum() == 0) return null
        key = math.key(premaster(a))
        if (!MessageDigest.isEqual(m1, math.proofOfPhone(user, salt, a, public, key))) return null
        return math.proofOfTv(a, m1, key)
    }
}
