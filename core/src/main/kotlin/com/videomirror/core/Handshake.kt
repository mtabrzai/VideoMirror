package com.videomirror.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher

/** Messages on the wire: a four-byte length, then that many bytes. */
internal class FrameIo(input: InputStream, output: OutputStream) {
    private val input = DataInputStream(BufferedInputStream(input))
    private val output = DataOutputStream(BufferedOutputStream(output))

    fun read(limit: Int): ByteArray {
        val size = input.readInt()
        if (size < 0 || size > limit) throw IOException("bad message size $size")
        return ByteArray(size).also(input::readFully)
    }

    fun write(bytes: ByteArray) {
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    fun readPlain(): Msg = try {
        Json.parseObject(String(read(Wire.HANDSHAKE_LIMIT), Charsets.UTF_8))
    } catch (e: JsonException) {
        throw IOException("not a VideoMirror message")
    }

    fun writePlain(m: Msg) = write(Json.write(m).toByteArray())
}

/** An encrypted message stream. Use it from one writing thread and one reading thread. */
internal class SealedChannel(private val io: FrameIo, sendKey: ByteArray, receiveKey: ByteArray) {
    private val seal = Sealer(sendKey, Cipher.ENCRYPT_MODE)
    private val open = Sealer(receiveKey, Cipher.DECRYPT_MODE)

    fun send(m: Msg) = io.write(seal.apply(Json.write(m).toByteArray()))

    fun receive(): Msg = try {
        Json.parseObject(String(open.apply(io.read(Wire.MESSAGE_LIMIT)), Charsets.UTF_8))
    } catch (e: java.security.GeneralSecurityException) {
        throw IOException("message was damaged or forged")
    } catch (e: JsonException) {
        throw IOException("message isn't valid")
    }
}

/** What the phone can prove itself with. */
internal sealed class Proof {
    class Code(val code: String) : Proof()
    class Token(val token: ByteArray) : Proof()
}

/** The other side said no. */
internal class Refused(val why: String, val waitSeconds: Int = 0) : IOException("refused: $why") {
    companion object {
        const val CODE = "code"
        const val WAIT = "wait"
        const val VERSION = "version"
        const val UNKNOWN_PHONE = "unknown"
        const val FAKE_TV = "fake"
    }
}

internal class Secured(val peer: Peer, val channel: SealedChannel, val byCode: Boolean)

/**
 * How a phone and a TV prove themselves to each other.
 *
 * phone: hello → tv: hi → phone: code (SRP) or token → … → tv: ok. After that everything is
 * encrypted with keys that depend on the proof and on every field exchanged so far. The TV proves
 * itself too, so a fake TV can't trick a phone into sending it the camera.
 */
internal class Handshake(private val io: FrameIo, private val me: Peer, private val random: SecureRandom) {
    private fun nonce() = ByteArray(16).also(random::nextBytes)

    private fun ByteArray.exactly(size: Int) = takeIf { it.size == size }

    private fun Msg.bytes(key: String, max: Int = 1024) =
        text(key)?.hexToBytes(max) ?: throw IOException("missing $key")

    private fun Msg.expect(type: String): Msg {
        if (this.type == "no") throw Refused(text("why") ?: "", number("s")?.toInt()?.coerceIn(0, 3600) ?: 0)
        if (this.type != type) throw IOException("expected $type")
        return this
    }

    private fun Msg.peer(fallback: String): Peer {
        val id = text("id")?.takeIf { it.length in 8..64 && it.all { c -> c.isLetterOrDigit() } } ?: throw IOException("bad id")
        return Peer(id, Peer.cleanName(text("name"), fallback))
    }

    private fun refuse(why: String, wait: Int = 0): Nothing {
        io.writePlain(msg("no", "why" to why, "s" to wait))
        throw Refused(why, wait)
    }

    /** [choose] picks the proof once the TV has said who it is, or returns null if a code is needed. */
    fun asPhone(choose: (tv: Peer, known: Boolean) -> Proof?): Secured {
        val myNonce = nonce()
        io.writePlain(msg("hello", "v" to Wire.VERSION, "id" to me.id, "name" to me.name, "n" to myNonce.toHex()))
        val hi = io.readPlain().expect("hi")
        val tv = hi.peer("TV")
        val tvNonce = hi.bytes("n").exactly(16) ?: throw IOException("bad nonce")
        val base = arrayOf(me.id.toByteArray(), me.name.toByteArray(), myNonce, tv.id.toByteArray(), hi.text("name").orEmpty().toByteArray(), tvNonce)
        when (val proof = choose(tv, hi.flag("known"))) {
            null -> throw NeedsCode(tv)
            is Proof.Token -> {
                val hash = transcript("token".toByteArray(), *base)
                io.writePlain(msg("token", "m" to hmac(proof.token, "phone".toByteArray(), hash).toHex()))
                val m = io.readPlain().expect("ok").bytes("m")
                if (!MessageDigest.isEqual(m, hmac(proof.token, "tv".toByteArray(), hash))) throw Refused(Refused.FAKE_TV)
                return secured(tv, SessionKeys(proof.token, hash), phone = true, byCode = false)
            }
            is Proof.Code -> {
                val srp = SrpPhone(USER, proof.code, random)
                io.writePlain(msg("code", "a" to srp.public.toString(16)))
                val reply = io.readPlain().expect("srp")
                val salt = reply.bytes("s").exactly(16) ?: throw IOException("bad salt")
                val b = reply.big("b")
                val m1 = srp.answer(salt, b) ?: throw Refused(Refused.FAKE_TV)
                io.writePlain(msg("proof", "m" to m1.toHex()))
                val m2 = io.readPlain().expect("ok").bytes("m")
                if (!srp.tvIsGenuine(m2)) throw Refused(Refused.FAKE_TV)
                val hash = transcript("code".toByteArray(), *base, salt, srp.public.toByteArray(), b.toByteArray())
                return secured(tv, SessionKeys(srp.key, hash), phone = true, byCode = true)
            }
        }
    }

    interface TvSide {
        fun tokenOf(phoneId: String): ByteArray?

        /** The code to check against, or null with a wait if too many wrong codes were tried. */
        fun currentCode(): String?
        fun waitSeconds(): Int

        /** Called with the result of each try. Returns false if the try must be refused after all. */
        fun codeTried(code: String, correct: Boolean): Boolean
    }

    fun asTv(side: TvSide): Secured {
        val hello = io.readPlain().expect("hello")
        if (hello.number("v") != Wire.VERSION.toLong()) refuse(Refused.VERSION)
        val phone = hello.peer("Phone")
        val phoneNonce = hello.bytes("n").exactly(16) ?: throw IOException("bad nonce")
        val token = side.tokenOf(phone.id)
        val myNonce = nonce()
        io.writePlain(msg("hi", "v" to Wire.VERSION, "id" to me.id, "name" to me.name, "n" to myNonce.toHex(), "known" to (token != null)))
        val base = arrayOf(phone.id.toByteArray(), hello.text("name").orEmpty().toByteArray(), phoneNonce, me.id.toByteArray(), me.name.toByteArray(), myNonce)
        val next = io.readPlain()
        when (next.type) {
            "token" -> {
                if (token == null) refuse(Refused.UNKNOWN_PHONE)
                val hash = transcript("token".toByteArray(), *base)
                if (!MessageDigest.isEqual(next.bytes("m"), hmac(token, "phone".toByteArray(), hash))) refuse(Refused.UNKNOWN_PHONE)
                io.writePlain(msg("ok", "m" to hmac(token, "tv".toByteArray(), hash).toHex()))
                return secured(phone, SessionKeys(token, hash), phone = false, byCode = false)
            }
            "code" -> {
                val code = side.currentCode() ?: refuse(Refused.WAIT, side.waitSeconds())
                val a = next.big("a")
                val srp = SrpTv(USER, code, random)
                io.writePlain(msg("srp", "s" to srp.salt.toHex(), "b" to srp.public.toString(16)))
                val m2 = srp.check(a, io.readPlain().expect("proof").bytes("m"))
                if (!side.codeTried(code, m2 != null) || m2 == null) refuse(Refused.CODE, side.waitSeconds())
                io.writePlain(msg("ok", "m" to m2.toHex()))
                val hash = transcript("code".toByteArray(), *base, srp.salt, a.toByteArray(), srp.public.toByteArray())
                return secured(phone, SessionKeys(srp.key, hash), phone = false, byCode = true)
            }
            else -> throw IOException("unexpected ${next.type}")
        }
    }

    private fun Msg.big(key: String): BigInteger {
        val hex = text(key)
        if (hex.isNullOrEmpty() || hex.length > 800 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) throw IOException("bad $key")
        return BigInteger(hex, 16)
    }

    private fun secured(peer: Peer, keys: SessionKeys, phone: Boolean, byCode: Boolean) = Secured(
        peer,
        if (phone) SealedChannel(io, keys.phoneToTv, keys.tvToPhone) else SealedChannel(io, keys.tvToPhone, keys.phoneToTv),
        byCode,
    )

    class NeedsCode(val tv: Peer) : IOException("needs the room code")

    private companion object {
        const val USER = "videomirror"
    }
}
