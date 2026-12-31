package com.videomirror.shared

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import com.videomirror.core.KnownTvs
import com.videomirror.core.Peer
import com.videomirror.core.TrustedPhones
import com.videomirror.core.hexToBytes
import com.videomirror.core.toHex
import java.security.SecureRandom

/** Who this device is to the other one: a random id made on first use, and the name its owner gave it. */
object Identity {
    fun of(context: Context, fallbackName: String): Peer {
        val prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE)
        val id = prefs.getString("id", null) ?: ByteArray(8).also(SecureRandom()::nextBytes).toHex().also {
            prefs.edit().putString("id", it).apply()
        }
        return Peer(id, Peer.cleanName(deviceName(context), fallbackName))
    }

    private fun deviceName(context: Context): String? =
        Settings.Global.getString(context.contentResolver, "device_name")?.takeIf(String::isNotBlank) ?: Build.MODEL
}

/**
 * The secrets shared with paired devices. They stay in the app's private storage, and the manifests
 * keep them out of backups, so a copy of the app on another device can't pretend to be this one.
 */
private class Secrets(context: Context) {
    val prefs: SharedPreferences = context.getSharedPreferences("pairings", Context.MODE_PRIVATE)
    fun get(id: String) = prefs.getString("token.$id", null)?.hexToBytes()?.takeIf { it.size == 32 }
    fun put(peer: Peer, token: ByteArray) =
        prefs.edit().putString("token.${peer.id}", token.toHex()).putString("name.${peer.id}", peer.name).apply()
}

/** The TV's list of phones that may connect without a code. */
class PhoneStore(context: Context) : TrustedPhones {
    private val secrets = Secrets(context)
    override fun token(phoneId: String) = secrets.get(phoneId)
    override fun trust(phone: Peer, token: ByteArray) = secrets.put(phone, token)
    override fun forgetAll() = secrets.prefs.edit().clear().apply()
    fun isEmpty() = secrets.prefs.all.isEmpty()
}

/** The phone's list of TVs that it has paired with. */
class TvStore(context: Context) : KnownTvs {
    private val secrets = Secrets(context)
    override fun token(tvId: String) = secrets.get(tvId)
    override fun remember(tv: Peer, token: ByteArray) = secrets.put(tv, token)
    fun knows(tvId: String) = secrets.get(tvId) != null

    /** Remembers where a TV was, to look there first next time. Some routers don't pass on questions to everyone. */
    fun sawAt(tvId: String, host: String) = secrets.prefs.edit().putString("host.$tvId", host).apply()
    fun lastSeenAt(): List<String> = secrets.prefs.all.filterKeys { it.startsWith("host.") }.values.filterIsInstance<String>()
}
