package com.shomer.messages.util

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The password in front of the whitelist / blacklist settings.
 *
 * Only a salted, slow hash is kept, in a file of its own: the settings file and the message
 * backup are written from the default preferences and never see it, and Android's own backup is
 * off for this app. There is no other way in: whoever forgets it can only clear the app's data.
 */
class ChatFilterLock private constructor(private val context: Context) {

    companion object {
        const val MIN_LENGTH = 4
        const val MAX_LENGTH = 32
        private const val FILE = "chat_filter_lock"
        private const val ROUNDS = 60_000
        private const val BITS = 256
        private const val HMAC256 = "PBKDF2WithHmacSHA256"
        private const val HMAC1 = "PBKDF2WithHmacSHA1"
        /** Wrong tries in a row before the first wait. */
        const val FREE_TRIES = 5
        private val WAITS = longArrayOf(30_000, 60_000, 120_000, 300_000, 900_000)

        fun get(context: Context) = ChatFilterLock(context.applicationContext)

        fun hash(password: CharArray, salt: ByteArray, rounds: Int, algorithm: String): ByteArray {
            val spec = PBEKeySpec(password, salt, rounds, BITS)
            try {
                return SecretKeyFactory.getInstance(algorithm).generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
        }

        /** The wait that follows this many wrong tries in a row. */
        fun waitAfter(fails: Int): Long =
            if (fails < FREE_TRIES) 0 else WAITS[(fails - FREE_TRIES).coerceAtMost(WAITS.lastIndex)]

        /**
         * What is left of a wait. It counts by the time since the phone started, so setting the
         * clock ahead does not shorten it; after a restart of the phone it runs again in full.
         */
        fun waitLeft(wait: Long, startedAt: Long, sameBoot: Boolean, now: Long): Long = when {
            wait <= 0 -> 0
            !sameBoot || now < startedAt -> wait
            else -> (wait - (now - startedAt)).coerceAtLeast(0)
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    enum class Answer { RIGHT, WRONG, WAIT, NOT_SAVED }

    private val sp: SharedPreferences get() = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    val isSet: Boolean get() = sp.contains("hash")

    /** Which keys the password was typed with, so that the field starts right. */
    val letters: Boolean get() = sp.getBoolean("letters", false)

    /** Slow on purpose: never on the main thread. False when Android could not save it. */
    fun set(password: String, letters: Boolean): Boolean {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val (algorithm, hash) = try {
            HMAC256 to hash(password.toCharArray(), salt, ROUNDS, HMAC256)
        } catch (_: NoSuchAlgorithmException) {  // before Android 8
            HMAC1 to hash(password.toCharArray(), salt, ROUNDS, HMAC1)
        }
        return sp.edit().clear()
            .putString("algorithm", algorithm).putInt("rounds", ROUNDS)
            .putString("salt", hex(salt)).putString("hash", hex(hash))
            .putBoolean("letters", letters)
            .commit()
    }

    /** Slow on purpose: never on the main thread. */
    fun check(password: String): Answer = synchronized(Companion) { checkOnce(password) }

    private fun checkOnce(password: String): Answer {
        if (waitLeft() > 0) return Answer.WAIT
        val saved = sp
        val hash = saved.getString("hash", null) ?: return Answer.WRONG
        // Counted before it is checked: closing the app in the middle does not give a free try.
        val fails = saved.getInt("fails", 0) + 1
        if (!saved.edit().putInt("fails", fails).putLong("wait", waitAfter(fails))
                .putLong("wait_from", SystemClock.elapsedRealtime()).putInt("boot", boot()).commit()) return Answer.NOT_SAVED
        val tried = hash(password.toCharArray(), bytes(saved.getString("salt", "").orEmpty()),
            saved.getInt("rounds", ROUNDS), saved.getString("algorithm", HMAC256) ?: HMAC256)
        if (!MessageDigest.isEqual(tried, bytes(hash))) return Answer.WRONG
        saved.edit().remove("fails").remove("wait").remove("wait_from").remove("boot").commit()
        return Answer.RIGHT
    }

    /** Milliseconds until the next try is allowed; 0 = now. */
    fun waitLeft(): Long {
        val saved = sp
        val wait = saved.getLong("wait", 0)
        if (wait <= 0) return 0
        val now = SystemClock.elapsedRealtime()
        val from = saved.getLong("wait_from", 0)
        val sameBoot = saved.getInt("boot", -1) == boot() && now >= from
        if (!sameBoot) saved.edit().putLong("wait_from", now).putInt("boot", boot()).commit()
        return waitLeft(wait, from, sameBoot, now)
    }

    private fun boot(): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, "boot_count", 0)
    }.getOrDefault(0)
}
