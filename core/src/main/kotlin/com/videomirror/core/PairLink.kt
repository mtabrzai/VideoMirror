package com.videomirror.core

/**
 * The link inside the TV's QR code: where the TV is, and the room code. It's short and in capitals,
 * because that gives a QR code with few, big squares that a phone can read from the couch.
 */
data class PairLink(val address: TvAddress, val code: String) {
    override fun toString() = "VIDEOMIRROR://$address/$code"

    companion object {
        private val FORM = Regex("videomirror://([0-9.]{7,15})(?::([0-9]{1,5}))?/([a-z]{4})/?", RegexOption.IGNORE_CASE)

        /** Returns null for anything that isn't a TV's link. Any website can open one, so only home addresses count. */
        fun parse(text: String): PairLink? {
            val (host, port, code) = FORM.matchEntire(text)?.destructured ?: return null
            val address = parseTypedAddress(if (port.isEmpty()) host else "$host:$port") ?: return null
            return PairLink(address, code.uppercase(java.util.Locale.ROOT).takeIf(RoomCode::isValid) ?: return null)
        }
    }
}

/** An address that a person typed, such as `192.168.1.20` or `192.168.1.20:8772`. Null if it isn't one. */
fun parseTypedAddress(typed: String): TvAddress? {
    val t = typed.trim().removePrefix("http://").trimEnd('/')
    val host = t.substringBefore(':')
    val port = if (':' in t) t.substringAfter(':').toIntOrNull() ?: return null else Wire.PORT
    return if (LocalAddress.isPrivate(host) && port in 1..65535) TvAddress(host, port) else null
}
