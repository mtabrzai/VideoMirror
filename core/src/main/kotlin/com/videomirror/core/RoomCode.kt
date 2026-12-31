package com.videomirror.core

import java.security.SecureRandom

/** The four letters on the TV. There are no vowels, so a code never spells a word, rude or otherwise. */
object RoomCode {
    const val LENGTH = 4
    const val LETTERS = "BCDFGHJKLMNPQRSTVWXZ"

    fun create(random: SecureRandom = SecureRandom()) =
        String(CharArray(LENGTH) { LETTERS[random.nextInt(LETTERS.length)] })

    /** What a person typed, reduced to letters that can be in a code. */
    fun clean(typed: String) = typed.uppercase(java.util.Locale.ROOT).filter { it in LETTERS }.take(LENGTH)

    fun isValid(code: String) = code.length == LENGTH && code.all { it in LETTERS }
}

/**
 * Stops people guessing room codes. After [TRIES] wrong codes the code changes, and everyone has to
 * wait. The wait doubles each time, up to five minutes.
 */
internal class CodeGuard(private val clock: () -> Long) {
    private var failures = 0
    private var lockouts = 0
    private var lockedUntil = Long.MIN_VALUE

    /** Whole seconds until codes are accepted again, or 0. */
    fun waitSeconds(): Int {
        val left = if (lockedUntil == Long.MIN_VALUE) 0 else lockedUntil - clock()
        return if (left <= 0) 0 else ((left + 999) / 1000).toInt()
    }

    /** Returns true if the TV has to show a new code. */
    fun failed(): Boolean {
        if (++failures < TRIES) return false
        failures = 0
        lockedUntil = clock() + minOf(FIRST_WAIT shl minOf(lockouts, 10), LONGEST_WAIT)
        lockouts++
        return true
    }

    fun succeeded() {
        failures = 0
        lockouts = 0
        lockedUntil = Long.MIN_VALUE
    }

    companion object {
        const val TRIES = 5
        private const val FIRST_WAIT = 10_000L
        private const val LONGEST_WAIT = 300_000L
    }
}
