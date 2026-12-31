package com.videomirror.core

/** What the TV and the phone must agree on. See docs/protocol.md. */
object Wire {
    const val VERSION = 2

    /** TCP port for pairing and control, and UDP port for finding TVs. */
    const val PORT = 8772

    /** Largest message before the other side has proved itself. */
    internal const val HANDSHAKE_LIMIT = 4 * 1024

    /** Largest message afterwards. A session description is about 5 KB. */
    internal const val MESSAGE_LIMIT = 256 * 1024
}

/** One end of a connection: a TV or a phone. [id] is random and stays the same for each install. */
data class Peer(val id: String, val name: String) {
    companion object {
        const val MAX_NAME = 60

        /** Names come from the other device, so strip anything that could garble the screen. */
        fun cleanName(raw: String?, fallback: String): String {
            val name = raw.orEmpty().filter { !it.isISOControl() && it.category != CharCategory.FORMAT }
                .replace(Regex("\\s+"), " ").trim().take(MAX_NAME)
                .let { if (it.isNotEmpty() && it.last().isHighSurrogate()) it.dropLast(1) else it }
            return name.ifEmpty { fallback }
        }
    }
}

/** Where a TV can be reached. [tv] is null when only an address was typed in. */
data class TvAddress(val host: String, val port: Int = Wire.PORT, val tv: Peer? = null) {
    override fun toString() = if (port == Wire.PORT) host else "$host:$port"
}

/** How long to wait for things, in milliseconds. Tests use shorter times. */
data class Timings(
    val dial: Int = 4_000,
    val handshake: Int = 10_000,
    val pingEvery: Long = 2_000,
    /** A link that has been silent for this long is dead, even if the socket looks open. */
    val deadAfter: Long = 7_000,
    /** The TV keeps a dropped phone's place for this long. */
    val holdSeat: Long = 30_000,
    /** The phone keeps trying to get back for this long. */
    val retryFor: Long = 120_000,
    val retrySteps: List<Long> = listOf(300, 1_000, 2_000, 3_000),
)

typealias Msg = Map<String, Any?>

fun msg(type: String, vararg fields: Pair<String, Any?>): Msg =
    LinkedHashMap<String, Any?>().apply { put("t", type); putAll(fields) }

val Msg.type: String get() = this["t"] as? String ?: ""
fun Msg.text(key: String): String? = this[key] as? String
fun Msg.number(key: String): Long? = (this[key] as? Number)?.toLong()
fun Msg.flag(key: String): Boolean = this[key] == true
