package com.privatetube.app.data

import java.security.MessageDigest
import java.security.SecureRandom

/** The app's text size choices. [scale] multiplies every `sp` size of the layout. */
enum class FontSize(val id: Int, val scale: Float) {
    // New ids: the numbers 0..3 belonged to the earlier set of four sizes, and a saved one of those must not
    // silently turn into a different size.
    Medium(10, 0.76f),
    Large(11, 0.88f),
    ;

    companion object {
        val Default = Medium
        fun fromId(id: Int?): FontSize = entries.firstOrNull { it.id == id } ?: Default
    }
}

/**
 * Too many wrong PINs in a row: after [MAX_FAILS] the entry is closed for [LOCK_MS]. The end time is stored (see
 * UserDataStore), so leaving or restarting the app does not shorten the wait.
 */
object PinLockout {
    const val MAX_FAILS = 3
    const val LOCK_MS = 5 * 60_000L

    /** Milliseconds left until [until]; never more than the whole lock time, so a clock moved back cannot lock for good. */
    fun remainingMs(until: Long, now: Long): Long = (until - now).coerceIn(0L, LOCK_MS)

    /** "04:59" for the countdown (a started second counts as whole). */
    fun format(remainingMs: Long): String {
        val seconds = (remainingMs + 999) / 1000
        return "%02d:%02d".format(java.util.Locale.ROOT, seconds / 60, seconds % 60)
    }
}

/**
 * PIN storage: a random salt plus the SHA-256 of salt+PIN, so the digits themselves are not kept on the device.
 * (A 4-digit PIN is only a casual lock against someone picking up the remote; it is not strong protection.)
 */
object Pin {
    const val LENGTH = 4

    fun record(pin: String): String {
        val salt = ByteArray(8).also { SecureRandom().nextBytes(it) }
        return hex(salt) + ":" + hex(hash(salt, pin))
    }

    fun matches(pin: String, record: String): Boolean {
        val parts = record.split(':')
        if (parts.size != 2) return false
        val salt = unhex(parts[0]) ?: return false
        val stored = parts[1]
        // Compared as plain text by our own loop, every character, all of the same length. (The library comparison
        // MessageDigest.isEqual is not used: on one TV box any PIN was accepted, and this does not depend on it.)
        val entered = hex(hash(salt, pin))
        if (stored.length != SHA256_HEX_LENGTH || entered.length != SHA256_HEX_LENGTH) return false
        var difference = 0
        for (i in 0 until SHA256_HEX_LENGTH) difference = difference or (stored[i].code xor entered[i].code)
        return difference == 0
    }

    private const val SHA256_HEX_LENGTH = 64

    private fun hash(salt: ByteArray, pin: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(salt + pin.toByteArray(Charsets.UTF_8))

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun unhex(s: String): ByteArray? =
        if (s.length % 2 != 0 || s.isEmpty()) null
        else runCatching { ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }.getOrNull()
}
