package com.videomirror.core

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val HEX = "0123456789abcdef"

fun ByteArray.toHex(): String = buildString(size * 2) {
    for (b in this@toHex) {
        append(HEX[(b.toInt() shr 4) and 15])
        append(HEX[b.toInt() and 15])
    }
}

/** Returns null for anything that isn't clean hex, because the text comes from another device. */
fun String.hexToBytes(maxBytes: Int = 1024): ByteArray? {
    if (length % 2 != 0 || length > maxBytes * 2) return null
    val out = ByteArray(length / 2)
    for (i in out.indices) {
        val hi = Character.digit(this[2 * i], 16)
        val lo = Character.digit(this[2 * i + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

internal fun sha256(vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }

internal fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); parts.forEach(::update); doFinal() }

/** Joins fields so that no two different lists of fields give the same bytes. */
internal fun transcript(vararg fields: ByteArray): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    for (f in fields) {
        md.update(byteArrayOf((f.size ushr 24).toByte(), (f.size ushr 16).toByte(), (f.size ushr 8).toByte(), f.size.toByte()))
        md.update(f)
    }
    return md.digest()
}

/** The two one-way keys of a session (HKDF-SHA256, RFC 5869, one block for each key). */
internal class SessionKeys(secret: ByteArray, transcript: ByteArray) {
    private val prk = hmac(transcript, secret)
    val phoneToTv = expand("videomirror/2 phone to tv")
    val tvToPhone = expand("videomirror/2 tv to phone")
    private fun expand(label: String) = hmac(prk, label.toByteArray(), byteArrayOf(1))
}

/** AES-256-GCM with a counter, so a message can't be read, changed, replayed or reordered. */
internal class Sealer(key: ByteArray, private val mode: Int) {
    private val key = SecretKeySpec(key, "AES")
    private var count = 0L

    fun apply(bytes: ByteArray): ByteArray {
        val nonce = ByteArray(12)
        for (i in 0 until 8) nonce[4 + i] = (count ushr (56 - 8 * i)).toByte()
        count++
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, this@Sealer.key, GCMParameterSpec(128, nonce))
            doFinal(bytes)
        }
    }
}
