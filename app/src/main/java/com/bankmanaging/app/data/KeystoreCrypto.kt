package com.bankmanaging.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Typed internal error taxonomy for Android Keystore and AES-GCM operations.
 *
 * Intentionally carries no exception messages, stack traces, key aliases, ciphertext,
 * or sensitive preference values so callers cannot accidentally leak internals.
 */
sealed interface CryptoError {
    /** No encryption key exists under the configured alias in Android Keystore. */
    data object KeyMissing : CryptoError

    /** The Keystore key was permanently invalidated by the OS/device security state. */
    data object KeyPermanentlyInvalidated : CryptoError

    /** The Keystore entry exists, but its key material cannot be recovered. */
    data object KeyUnrecoverable : CryptoError

    /** The cipher provider rejected the key as invalid for AES-GCM. */
    data object InvalidKey : CryptoError

    /** Stored value carries an unrecognized encryption envelope prefix or version. */
    data object UnsupportedFormat : CryptoError

    /** Stored value has invalid Base64 encoding or malformed IV/tag payload bounds. */
    data object MalformedCiphertext : CryptoError

    /** AES-GCM authentication tag verification failed (corrupted, tampered, or mismatched key). */
    data object AuthenticationFailed : CryptoError

    /** A previous recovery cleared DataStore entries, but Keystore key cleanup is still pending. */
    data object RecoveryPending : CryptoError

    /** Any other Keystore provider or JCE cryptographic failure. */
    data object GeneralFailure : CryptoError

    /** True when the underlying Keystore key itself is unavailable to decrypt stored data. */
    val isKeyUnavailable: Boolean
        get() = this is KeyMissing || this is KeyPermanentlyInvalidated || this is KeyUnrecoverable
}

sealed interface EncryptResult {
    data class Success(val encodedValue: String) : EncryptResult
    data class Failure(val error: CryptoError) : EncryptResult
}

sealed interface DecryptResult {
    data class Success(val plaintext: String) : DecryptResult
    data class Failure(val error: CryptoError) : DecryptResult
}

sealed interface KeyResetResult {
    data object Success : KeyResetResult
    data class Failure(val error: CryptoError) : KeyResetResult
}

/**
 * Abstraction for encrypting/decrypting sensitive local preference values.
 * Production uses [KeystoreCrypto] backed by AndroidKeyStore.
 */
interface SensitiveDataCipher {
    fun isEncryptedValue(value: String?): Boolean
    fun hasSupportedEnvelope(value: String?): Boolean
    fun encrypt(plaintext: String, allowCreateKey: Boolean = true): EncryptResult
    fun decrypt(encoded: String): DecryptResult

    /**
     * Non-destructive preflight check verifying the Keystore provider can be loaded before
     * any destructive DataStore clearing begins. Must NOT delete or modify keys.
     */
    fun checkKeystoreAccessibleForCleanup(): KeyResetResult = KeyResetResult.Success

    fun resetKey(): KeyResetResult
}

/**
 * Shared AES-256-GCM envelope framing, strict Base64 codec, and typed exception mapping
 * used by [KeystoreCrypto]. Operates purely on standard JCE primitives so framing and
 * error-mapping behavior can be verified directly in JVM tests without faking AndroidKeyStore.
 */
internal object AesGcmEnvelope {

    const val ENVELOPE_PREFIX = "enc:"
    const val ENCRYPTED_PREFIX = "enc:v1:"
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val GCM_TAG_LENGTH_BITS = 128
    const val GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8
    const val GCM_IV_LENGTH_BYTES = 12

    fun isEncryptedValue(value: String?): Boolean {
        return value != null && value.startsWith(ENVELOPE_PREFIX)
    }

    fun hasSupportedEnvelope(value: String?): Boolean {
        return value != null && value.startsWith(ENCRYPTED_PREFIX)
    }

    fun encryptWithKey(plaintext: String, secretKey: SecretKey): EncryptResult {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            if (iv == null || iv.size != GCM_IV_LENGTH_BYTES) {
                return EncryptResult.Failure(CryptoError.GeneralFailure)
            }

            val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)

            EncryptResult.Success(ENCRYPTED_PREFIX + StrictBase64.encode(combined))
        } catch (e: Throwable) {
            if (e is Error) throw e
            EncryptResult.Failure(mapException(e))
        }
    }

    fun decryptWithKeyProvider(
        encoded: String,
        keyProvider: () -> KeyLookupResult
    ): DecryptResult {
        if (!encoded.startsWith(ENVELOPE_PREFIX) || !encoded.startsWith(ENCRYPTED_PREFIX)) {
            return DecryptResult.Failure(CryptoError.UnsupportedFormat)
        }

        val payloadBase64 = encoded.removePrefix(ENCRYPTED_PREFIX)
        val combined = StrictBase64.decodeOrNull(payloadBase64)
            ?: return DecryptResult.Failure(CryptoError.MalformedCiphertext)

        // Minimum valid AES-GCM payload is 12-byte IV + 16-byte authentication tag (empty plaintext allowed).
        if (combined.size < GCM_IV_LENGTH_BYTES + GCM_TAG_LENGTH_BYTES) {
            return DecryptResult.Failure(CryptoError.MalformedCiphertext)
        }

        val iv = combined.copyOfRange(0, GCM_IV_LENGTH_BYTES)
        val ciphertext = combined.copyOfRange(GCM_IV_LENGTH_BYTES, combined.size)

        val secretKey = when (val keyResult = keyProvider()) {
            is KeyLookupResult.Found -> keyResult.key
            is KeyLookupResult.Failure -> return DecryptResult.Failure(keyResult.error)
        }

        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            val plaintextBytes = cipher.doFinal(ciphertext)
            DecryptResult.Success(String(plaintextBytes, StandardCharsets.UTF_8))
        } catch (e: Throwable) {
            if (e is Error) throw e
            DecryptResult.Failure(mapException(e))
        }
    }

    internal fun mapException(throwable: Throwable): CryptoError {
        return when {
            isKeyPermanentlyInvalidated(throwable) -> CryptoError.KeyPermanentlyInvalidated
            throwable is AEADBadTagException -> CryptoError.AuthenticationFailed
            throwable is UnrecoverableKeyException -> CryptoError.KeyUnrecoverable
            throwable is InvalidKeyException -> CryptoError.InvalidKey
            throwable is KeyStoreException -> CryptoError.GeneralFailure
            throwable is ProviderException -> CryptoError.GeneralFailure
            throwable is GeneralSecurityException -> CryptoError.GeneralFailure
            throwable is IllegalArgumentException -> CryptoError.MalformedCiphertext
            else -> CryptoError.GeneralFailure
        }
    }

    private fun isKeyPermanentlyInvalidated(throwable: Throwable): Boolean {
        if (throwable::class.java.name == "android.security.keystore.KeyPermanentlyInvalidatedException") {
            return true
        }
        return try {
            throwable is KeyPermanentlyInvalidatedException
        } catch (_: Throwable) {
            false
        }
    }
}

internal sealed interface KeyLookupResult {
    data class Found(val key: SecretKey) : KeyLookupResult
    data class Failure(val error: CryptoError) : KeyLookupResult
}

/**
 * Strict RFC 4648 Base64 codec (compatible with android.util.Base64.NO_WRAP) that works
 * identically across Android API 24+ and standard JVM tests, rejecting invalid characters
 * and malformed padding deterministically.
 */
internal object StrictBase64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (i in ALPHABET.indices) {
            this[ALPHABET[i].code] = i
        }
    }

    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i++].toInt() and 0xFF
            val hasB1 = i < data.size
            val b1 = if (hasB1) data[i++].toInt() and 0xFF else 0
            val hasB2 = i < data.size
            val b2 = if (hasB2) data[i++].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(ALPHABET[(triple shr 18) and 0x3F])
            out.append(ALPHABET[(triple shr 12) and 0x3F])
            out.append(if (hasB1) ALPHABET[(triple shr 6) and 0x3F] else '=')
            out.append(if (hasB2) ALPHABET[triple and 0x3F] else '=')
        }
        return out.toString()
    }

    fun decodeOrNull(input: String): ByteArray? {
        if (input.isEmpty() || input.length % 4 != 0) return null

        var padCount = 0
        if (input.endsWith("==")) {
            padCount = 2
        } else if (input.endsWith("=")) {
            padCount = 1
        }

        val outLen = (input.length / 4) * 3 - padCount
        if (outLen < 0) return null
        val out = ByteArray(outLen)

        var inIdx = 0
        var outIdx = 0
        val len = input.length
        while (inIdx < len) {
            val c0 = input[inIdx]
            val c1 = input[inIdx + 1]
            val c2 = input[inIdx + 2]
            val c3 = input[inIdx + 3]
            val isLastQuad = (inIdx + 4 == len)

            val v0 = decodeChar(c0)
            val v1 = decodeChar(c1)
            if (v0 < 0 || v1 < 0) return null

            val v2 = when {
                c2 == '=' -> {
                    if (!isLastQuad || c3 != '=') return null
                    0
                }
                else -> decodeChar(c2).also { if (it < 0) return null }
            }
            val v3 = when {
                c3 == '=' -> {
                    if (!isLastQuad) return null
                    0
                }
                else -> decodeChar(c3).also { if (it < 0) return null }
            }

            // Enforce canonical zeroed trailing bits in padded quads
            if (c2 == '=' && (v1 and 0x0F) != 0) return null
            if (c2 != '=' && c3 == '=' && (v2 and 0x03) != 0) return null

            val triple = (v0 shl 18) or (v1 shl 12) or (v2 shl 6) or v3
            out[outIdx++] = ((triple shr 16) and 0xFF).toByte()
            if (c2 != '=') {
                out[outIdx++] = ((triple shr 8) and 0xFF).toByte()
            }
            if (c3 != '=') {
                out[outIdx++] = (triple and 0xFF).toByte()
            }
            inIdx += 4
        }
        return out
    }

    private fun decodeChar(ch: Char): Int {
        val code = ch.code
        return if (code < 128) DECODE_TABLE[code] else -1
    }
}

/**
 * Android Keystore-backed AES-256-GCM encryption for sensitive local preferences.
 *
 * Keys are generated and stored exclusively inside AndroidKeyStore (hardware-backed where
 * supported by the device) and never written to source code, SharedPreferences, or DataStore.
 *
 * Existing keys are never silently recreated when decrypting or when encrypted entries
 * already exist in DataStore.
 */
object KeystoreCrypto : SensitiveDataCipher {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "com.bankmanaging.app.sensitive_prefs_aes_gcm_v1"

    const val ENVELOPE_PREFIX = AesGcmEnvelope.ENVELOPE_PREFIX
    const val ENCRYPTED_PREFIX = AesGcmEnvelope.ENCRYPTED_PREFIX

    private val keyLock = Any()

    override fun isEncryptedValue(value: String?): Boolean {
        return AesGcmEnvelope.isEncryptedValue(value)
    }

    override fun hasSupportedEnvelope(value: String?): Boolean {
        return AesGcmEnvelope.hasSupportedEnvelope(value)
    }

    /**
     * Encrypts [plaintext] using AES-256-GCM with a freshly generated random IV per write.
     *
     * When [allowCreateKey] is false, a missing key is reported as [CryptoError.KeyMissing]
     * instead of silently creating a replacement key under the same alias.
     */
    override fun encrypt(plaintext: String, allowCreateKey: Boolean): EncryptResult {
        val secretKey = when (val keyResult = resolveKeyForEncryption(allowCreateKey)) {
            is KeyLookupResult.Found -> keyResult.key
            is KeyLookupResult.Failure -> return EncryptResult.Failure(keyResult.error)
        }
        return AesGcmEnvelope.encryptWithKey(plaintext, secretKey)
    }

    /**
     * Decrypts a value formatted with [ENCRYPTED_PREFIX].
     * Never creates or modifies the Keystore key.
     */
    override fun decrypt(encoded: String): DecryptResult {
        return AesGcmEnvelope.decryptWithKeyProvider(encoded) {
            getExistingSecretKey()
        }
    }

    /**
     * Non-destructive preflight check verifying AndroidKeyStore can be opened before any
     * DataStore clearing takes place. Never deletes or modifies keys.
     */
    override fun checkKeystoreAccessibleForCleanup(): KeyResetResult {
        return synchronized(keyLock) {
            try {
                KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                KeyResetResult.Success
            } catch (e: Throwable) {
                if (e is Error) throw e
                KeyResetResult.Failure(AesGcmEnvelope.mapException(e))
            }
        }
    }

    /**
     * Explicitly deletes the current key alias from AndroidKeyStore as part of a
     * user-confirmed recovery flow when old encrypted preferences cannot be decrypted.
     */
    override fun resetKey(): KeyResetResult {
        return synchronized(keyLock) {
            try {
                val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                if (keyStore.containsAlias(KEY_ALIAS)) {
                    keyStore.deleteEntry(KEY_ALIAS)
                }
                KeyResetResult.Success
            } catch (e: Throwable) {
                if (e is Error) throw e
                KeyResetResult.Failure(AesGcmEnvelope.mapException(e))
            }
        }
    }

    private fun getExistingSecretKey(): KeyLookupResult {
        return synchronized(keyLock) {
            try {
                val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                if (!keyStore.containsAlias(KEY_ALIAS)) {
                    return KeyLookupResult.Failure(CryptoError.KeyMissing)
                }
                val entry = keyStore.getEntry(KEY_ALIAS, null)
                val secretKey = (entry as? KeyStore.SecretKeyEntry)?.secretKey
                    ?: return KeyLookupResult.Failure(CryptoError.KeyUnrecoverable)
                KeyLookupResult.Found(secretKey)
            } catch (e: Throwable) {
                if (e is Error) throw e
                KeyLookupResult.Failure(AesGcmEnvelope.mapException(e))
            }
        }
    }

    private fun resolveKeyForEncryption(allowCreateKey: Boolean): KeyLookupResult {
        return synchronized(keyLock) {
            try {
                val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                if (keyStore.containsAlias(KEY_ALIAS)) {
                    val entry = keyStore.getEntry(KEY_ALIAS, null)
                    val secretKey = (entry as? KeyStore.SecretKeyEntry)?.secretKey
                        ?: return KeyLookupResult.Failure(CryptoError.KeyUnrecoverable)
                    return KeyLookupResult.Found(secretKey)
                }
                if (!allowCreateKey) {
                    return KeyLookupResult.Failure(CryptoError.KeyMissing)
                }

                val keyGenerator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    KEYSTORE_PROVIDER
                )
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()

                keyGenerator.init(spec)
                KeyLookupResult.Found(keyGenerator.generateKey())
            } catch (e: Throwable) {
                if (e is Error) throw e
                KeyLookupResult.Failure(AesGcmEnvelope.mapException(e))
            }
        }
    }
}
