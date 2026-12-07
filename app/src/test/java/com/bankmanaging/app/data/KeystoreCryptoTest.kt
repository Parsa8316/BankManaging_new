package com.bankmanaging.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * JVM unit tests verifying [AesGcmEnvelope], [StrictBase64], and [CryptoError] mapping
 * using real JCE AES-256-GCM keys.
 *
 * Note: These tests verify the production AES-256-GCM framing, IV handling, Base64 decoding,
 * authentication-tag verification, and exception mapping; they do NOT claim to test hardware
 * AndroidKeyStore storage (which requires a real Android device/emulator runtime).
 */
class KeystoreCryptoTest {

    private fun generateTestAes256Key(): SecretKey {
        val keyBytes = ByteArray(32)
        SecureRandom().nextBytes(keyBytes)
        return SecretKeySpec(keyBytes, "AES")
    }

    @Test
    fun encryptAndDecrypt_roundTripsUtf8AndPersianText() {
        val key = generateTestAes256Key()
        val plaintext = """["BluBank","بانک ملت","+982000400"]"""

        val encResult = AesGcmEnvelope.encryptWithKey(plaintext, key)
        assertTrue(encResult is EncryptResult.Success)
        val encoded = (encResult as EncryptResult.Success).encodedValue
        assertTrue(AesGcmEnvelope.isEncryptedValue(encoded))
        assertTrue(AesGcmEnvelope.hasSupportedEnvelope(encoded))
        assertFalse(encoded.contains("BluBank"))

        val decResult = AesGcmEnvelope.decryptWithKeyProvider(encoded) { KeyLookupResult.Found(key) }
        assertEquals(DecryptResult.Success(plaintext), decResult)
    }

    @Test
    fun encryptAndDecrypt_handlesEmptyStringPlaintext() {
        val key = generateTestAes256Key()
        val encResult = AesGcmEnvelope.encryptWithKey("", key) as EncryptResult.Success
        val decResult = AesGcmEnvelope.decryptWithKeyProvider(encResult.encodedValue) {
            KeyLookupResult.Found(key)
        }
        assertEquals(DecryptResult.Success(""), decResult)
    }

    @Test
    fun encrypt_usesFreshRandomIvOnEveryOperation() {
        val key = generateTestAes256Key()
        val plaintext = "same-sensitive-value"

        val enc1 = (AesGcmEnvelope.encryptWithKey(plaintext, key) as EncryptResult.Success).encodedValue
        val enc2 = (AesGcmEnvelope.encryptWithKey(plaintext, key) as EncryptResult.Success).encodedValue

        assertNotEquals(enc1, enc2)

        val bytes1 = StrictBase64.decodeOrNull(enc1.removePrefix(AesGcmEnvelope.ENCRYPTED_PREFIX))!!
        val bytes2 = StrictBase64.decodeOrNull(enc2.removePrefix(AesGcmEnvelope.ENCRYPTED_PREFIX))!!
        val iv1 = bytes1.copyOfRange(0, AesGcmEnvelope.GCM_IV_LENGTH_BYTES)
        val iv2 = bytes2.copyOfRange(0, AesGcmEnvelope.GCM_IV_LENGTH_BYTES)

        assertFalse("Each encryption must generate a fresh 12-byte IV", iv1.contentEquals(iv2))
    }

    @Test
    fun decrypt_rejectsMalformedBase64Safely() {
        val key = generateTestAes256Key()
        val invalidPayloads = listOf(
            "enc:v1:",
            "enc:v1:!!!not_base64!!!",
            "enc:v1:abc", // invalid length % 4 != 0
            "enc:v1:AAAA====", // invalid padding
            "enc:v1:AA=A", // '=' not at end
            "enc:v1:AB==" // non-canonical trailing bits
        )

        for (payload in invalidPayloads) {
            val result = AesGcmEnvelope.decryptWithKeyProvider(payload) { KeyLookupResult.Found(key) }
            assertEquals(
                "Expected MalformedCiphertext for '$payload'",
                DecryptResult.Failure(CryptoError.MalformedCiphertext),
                result
            )
        }
    }

    @Test
    fun decrypt_rejectsTruncatedCiphertextPayload() {
        val key = generateTestAes256Key()
        // 27 bytes is 1 byte shorter than 12-byte IV + 16-byte GCM tag
        val tooShort = AesGcmEnvelope.ENCRYPTED_PREFIX + StrictBase64.encode(ByteArray(27) { 1 })
        val result = AesGcmEnvelope.decryptWithKeyProvider(tooShort) { KeyLookupResult.Found(key) }
        assertEquals(DecryptResult.Failure(CryptoError.MalformedCiphertext), result)
    }

    @Test
    fun decrypt_rejectsUnsupportedEnvelopeVersions() {
        val key = generateTestAes256Key()
        assertTrue(AesGcmEnvelope.isEncryptedValue("enc:v2:AAAA"))
        assertFalse(AesGcmEnvelope.hasSupportedEnvelope("enc:v2:AAAA"))

        val v2Result = AesGcmEnvelope.decryptWithKeyProvider("enc:v2:AAAA") { KeyLookupResult.Found(key) }
        assertEquals(DecryptResult.Failure(CryptoError.UnsupportedFormat), v2Result)

        val plainResult = AesGcmEnvelope.decryptWithKeyProvider("plaintext") { KeyLookupResult.Found(key) }
        assertEquals(DecryptResult.Failure(CryptoError.UnsupportedFormat), plainResult)
    }

    @Test
    fun decrypt_detectsAesGcmAuthenticationFailureOnTamperingOrWrongKey() {
        val key1 = generateTestAes256Key()
        val key2 = generateTestAes256Key()
        val encoded = (AesGcmEnvelope.encryptWithKey("[1000000,5000000]", key1) as EncryptResult.Success).encodedValue

        // 1. Tamper with a ciphertext/tag byte
        val raw = StrictBase64.decodeOrNull(encoded.removePrefix(AesGcmEnvelope.ENCRYPTED_PREFIX))!!
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xFF).toByte()
        val tampered = AesGcmEnvelope.ENCRYPTED_PREFIX + StrictBase64.encode(raw)

        val tamperedResult = AesGcmEnvelope.decryptWithKeyProvider(tampered) { KeyLookupResult.Found(key1) }
        assertEquals(DecryptResult.Failure(CryptoError.AuthenticationFailed), tamperedResult)

        // 2. Decrypt valid ciphertext with a different AES-256 key
        val wrongKeyResult = AesGcmEnvelope.decryptWithKeyProvider(encoded) { KeyLookupResult.Found(key2) }
        assertEquals(DecryptResult.Failure(CryptoError.AuthenticationFailed), wrongKeyResult)
    }

    @Test
    fun decrypt_reportsMissingKeyExplicitly() {
        val key = generateTestAes256Key()
        val encoded = (AesGcmEnvelope.encryptWithKey("secret", key) as EncryptResult.Success).encodedValue

        val missingKeyResult = AesGcmEnvelope.decryptWithKeyProvider(encoded) {
            KeyLookupResult.Failure(CryptoError.KeyMissing)
        }
        assertEquals(DecryptResult.Failure(CryptoError.KeyMissing), missingKeyResult)
        assertTrue(CryptoError.KeyMissing.isKeyUnavailable)
    }

    @Test
    fun mapException_distinguishesSecurityAndKeystoreExceptions() {
        assertEquals(CryptoError.AuthenticationFailed, AesGcmEnvelope.mapException(AEADBadTagException("tag")))
        assertEquals(CryptoError.KeyUnrecoverable, AesGcmEnvelope.mapException(UnrecoverableKeyException("unrec")))
        assertEquals(CryptoError.InvalidKey, AesGcmEnvelope.mapException(InvalidKeyException("invalid")))
        assertEquals(CryptoError.GeneralFailure, AesGcmEnvelope.mapException(KeyStoreException("ks")))
        assertEquals(CryptoError.GeneralFailure, AesGcmEnvelope.mapException(ProviderException("prov")))
        assertEquals(CryptoError.GeneralFailure, AesGcmEnvelope.mapException(GeneralSecurityException("gen")))
        assertEquals(CryptoError.MalformedCiphertext, AesGcmEnvelope.mapException(IllegalArgumentException("bad")))
    }
}
