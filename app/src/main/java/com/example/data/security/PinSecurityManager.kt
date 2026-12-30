package com.example.data.security

import android.content.Context
import android.os.Build
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Manages salted PBKDF2 PIN hashing, constant-time verification, and brute-force
 * backoff throttling stored strictly inside app-private SharedPreferences.
 */
class PinSecurityManager(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "obsidian_pin_store"
        private const val KEY_SALT = "pin_salt"
        private const val KEY_HASH = "pin_hash"
        private const val KEY_ALGO = "pin_algo"
        private const val KEY_LENGTH = "pin_length"
        private const val KEY_FAILED_ATTEMPTS = "failed_attempts"
        private const val KEY_LOCKOUT_UNTIL = "lockout_until_ms"

        private const val ITERATIONS = 100_000
        private const val KEY_BITS = 256
        private const val SALT_BYTES = 16
        private const val MAX_FREE_ATTEMPTS = 5
        private const val LOCKOUT_DURATION_MS = 30_000L
    }

    fun isPinConfigured(): Boolean {
        return !prefs.getString(KEY_HASH, null).isNullOrEmpty() &&
            !prefs.getString(KEY_SALT, null).isNullOrEmpty()
    }

    fun getPinLength(): Int = prefs.getInt(KEY_LENGTH, 4).coerceIn(4, 6)

    fun setPin(pin: String) {
        require(pin.length in 4..6 && pin.all { it.isDigit() }) {
            "PIN must be 4 to 6 numeric digits"
        }
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val algo = preferredAlgorithm()
        val hash = deriveKey(pin, salt, algo)
        prefs.edit()
            .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString(KEY_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
            .putString(KEY_ALGO, algo)
            .putInt(KEY_LENGTH, pin.length)
            .putInt(KEY_FAILED_ATTEMPTS, 0)
            .putLong(KEY_LOCKOUT_UNTIL, 0L)
            .apply()
    }

    fun getRemainingLockoutMs(): Long {
        val until = prefs.getLong(KEY_LOCKOUT_UNTIL, 0L)
        return (until - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    fun getFailedAttempts(): Int = prefs.getInt(KEY_FAILED_ATTEMPTS, 0)

    sealed class VerifyResult {
        data object Success : VerifyResult()
        data class Invalid(val remainingAttempts: Int) : VerifyResult()
        data class LockedOut(val remainingMs: Long) : VerifyResult()
    }

    fun verifyPin(pin: String): VerifyResult {
        val remainingLockout = getRemainingLockoutMs()
        if (remainingLockout > 0L) {
            return VerifyResult.LockedOut(remainingLockout)
        }
        val saltB64 = prefs.getString(KEY_SALT, null) ?: return VerifyResult.Invalid(MAX_FREE_ATTEMPTS)
        val hashB64 = prefs.getString(KEY_HASH, null) ?: return VerifyResult.Invalid(MAX_FREE_ATTEMPTS)
        val algo = prefs.getString(KEY_ALGO, preferredAlgorithm()) ?: preferredAlgorithm()

        val salt = Base64.decode(saltB64, Base64.NO_WRAP)
        val expectedHash = Base64.decode(hashB64, Base64.NO_WRAP)
        val candidateHash = deriveKey(pin, salt, algo)

        return if (MessageDigest.isEqual(expectedHash, candidateHash)) {
            prefs.edit()
                .putInt(KEY_FAILED_ATTEMPTS, 0)
                .putLong(KEY_LOCKOUT_UNTIL, 0L)
                .apply()
            VerifyResult.Success
        } else {
            val attempts = prefs.getInt(KEY_FAILED_ATTEMPTS, 0) + 1
            if (attempts >= MAX_FREE_ATTEMPTS) {
                val lockoutUntil = System.currentTimeMillis() + LOCKOUT_DURATION_MS
                prefs.edit()
                    .putInt(KEY_FAILED_ATTEMPTS, 0)
                    .putLong(KEY_LOCKOUT_UNTIL, lockoutUntil)
                    .apply()
                VerifyResult.LockedOut(LOCKOUT_DURATION_MS)
            } else {
                prefs.edit()
                    .putInt(KEY_FAILED_ATTEMPTS, attempts)
                    .apply()
                VerifyResult.Invalid(MAX_FREE_ATTEMPTS - attempts)
            }
        }
    }

    fun resetFailuresOnBiometricSuccess() {
        prefs.edit()
            .putInt(KEY_FAILED_ATTEMPTS, 0)
            .putLong(KEY_LOCKOUT_UNTIL, 0L)
            .apply()
    }

    fun clearPin() {
        prefs.edit().clear().apply()
    }

    private fun preferredAlgorithm(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            "PBKDF2WithHmacSHA256"
        } else {
            "PBKDF2WithHmacSHA1"
        }

    private fun deriveKey(pin: String, salt: ByteArray, algorithm: String): ByteArray {
        val chars = pin.toCharArray()
        return try {
            val spec = PBEKeySpec(chars, salt, ITERATIONS, KEY_BITS)
            SecretKeyFactory.getInstance(algorithm).generateSecret(spec).encoded
        } finally {
            chars.fill('\u0000')
        }
    }
}
