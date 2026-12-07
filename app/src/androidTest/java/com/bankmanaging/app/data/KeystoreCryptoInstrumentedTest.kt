package com.bankmanaging.app.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.util.UUID

/**
 * Real Android Keystore instrumentation tests exercising [KeystoreCrypto] and
 * [PreferencesRepository] directly against the device/emulator AndroidKeyStore provider.
 *
 * Run locally on a connected device or emulator with:
 *   ./gradlew connectedDebugAndroidTest --no-daemon
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class KeystoreCryptoInstrumentedTest {

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "com.bankmanaging.app.sensitive_prefs_aes_gcm_v1"
    }

    private fun deleteRealKeystoreAliasIfPresent() {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (ks.containsAlias(KEY_ALIAS)) {
            ks.deleteEntry(KEY_ALIAS)
        }
    }

    private fun keystoreContainsAlias(): Boolean {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        return ks.containsAlias(KEY_ALIAS)
    }

    @Before
    fun setUp() {
        deleteRealKeystoreAliasIfPresent()
    }

    @After
    fun tearDown() {
        deleteRealKeystoreAliasIfPresent()
    }

    @Test
    fun realAndroidKeyStore_generatesKeyAndRoundTripsUtf8Plaintext() {
        assertFalse(keystoreContainsAlias())

        val plaintext = """["BluBank","+982000400","بانک ملت"]"""
        val encResult = KeystoreCrypto.encrypt(plaintext, allowCreateKey = true)
        assertTrue(encResult is EncryptResult.Success)
        val encoded = (encResult as EncryptResult.Success).encodedValue

        assertTrue(keystoreContainsAlias())
        assertTrue(encoded.startsWith(KeystoreCrypto.ENCRYPTED_PREFIX))
        assertFalse(encoded.contains("BluBank"))

        val decResult = KeystoreCrypto.decrypt(encoded)
        assertEquals(DecryptResult.Success(plaintext), decResult)
    }

    @Test
    fun realAndroidKeyStore_repeatedEncryptionUsesFreshRandomIvs() {
        val plaintext = """[5000000,10000000]"""
        val enc1 = (KeystoreCrypto.encrypt(plaintext, allowCreateKey = true) as EncryptResult.Success).encodedValue
        val enc2 = (KeystoreCrypto.encrypt(plaintext, allowCreateKey = true) as EncryptResult.Success).encodedValue

        assertNotEquals(enc1, enc2)
        assertEquals(DecryptResult.Success(plaintext), KeystoreCrypto.decrypt(enc1))
        assertEquals(DecryptResult.Success(plaintext), KeystoreCrypto.decrypt(enc2))
    }

    @Test
    fun realAndroidKeyStore_preflightCheckSucceedsWithoutDeletingExistingKey() {
        assertTrue(KeystoreCrypto.encrypt("secret", allowCreateKey = true) is EncryptResult.Success)
        assertTrue(keystoreContainsAlias())

        assertEquals(KeyResetResult.Success, KeystoreCrypto.checkKeystoreAccessibleForCleanup())
        assertTrue(keystoreContainsAlias())
    }

    @Test
    fun realAndroidKeyStore_missingKeyIsReportedExplicitlyAndNotCreatedWhenDisallowed() {
        // Generate key, encrypt a value, then remove the key from AndroidKeyStore
        val encoded = (KeystoreCrypto.encrypt("sensitive_payload", allowCreateKey = true) as EncryptResult.Success)
            .encodedValue
        assertEquals(KeyResetResult.Success, KeystoreCrypto.resetKey())
        assertFalse(keystoreContainsAlias())

        // Decrypt must report KeyMissing and must NOT recreate the alias
        assertEquals(
            DecryptResult.Failure(CryptoError.KeyMissing),
            KeystoreCrypto.decrypt(encoded)
        )
        assertFalse(keystoreContainsAlias())

        // Encrypt with allowCreateKey = false must report KeyMissing and NOT recreate the alias
        assertEquals(
            EncryptResult.Failure(CryptoError.KeyMissing),
            KeystoreCrypto.encrypt("another_payload", allowCreateKey = false)
        )
        assertFalse(keystoreContainsAlias())
    }

    @Test
    fun realAndroidKeyStore_resetKeyDeletesAliasAndIsIdempotent() {
        assertTrue(KeystoreCrypto.encrypt("payload", allowCreateKey = true) is EncryptResult.Success)
        assertTrue(keystoreContainsAlias())

        assertEquals(KeyResetResult.Success, KeystoreCrypto.resetKey())
        assertFalse(keystoreContainsAlias())

        // Calling resetKey again when alias is absent must still succeed cleanly
        assertEquals(KeyResetResult.Success, KeystoreCrypto.resetKey())
        assertFalse(keystoreContainsAlias())
    }

    @Test
    fun realAndroidKeyStore_malformedAndUnsupportedPayloadsReturnTypedErrors() {
        assertTrue(KeystoreCrypto.encrypt("init", allowCreateKey = true) is EncryptResult.Success)

        assertEquals(
            DecryptResult.Failure(CryptoError.UnsupportedFormat),
            KeystoreCrypto.decrypt("enc:v2:AAAAAAAAAAAAAAAAAAAA")
        )
        assertEquals(
            DecryptResult.Failure(CryptoError.MalformedCiphertext),
            KeystoreCrypto.decrypt("enc:v1:!!!not_valid_base64!!!")
        )
    }

    @Test
    fun preferencesRepository_withRealAndroidKeyStore_preservesDataAndRecoversCleanly() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val storeFile = File(context.cacheDir, "ks_instr_${UUID.randomUUID()}.preferences_pb")
        try {
            val ds = PreferenceDataStoreFactory.create(
                scope = backgroundScope,
                produceFile = { storeFile }
            )
            val repo = PreferencesRepository(ds, KeystoreCrypto, Mutex())

            repo.setThemeMode(ThemeMode.DARK)
            assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank", "Saman")))
            val savedCiphertext = ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS]!!
            assertTrue(keystoreContainsAlias())

            // Simulate key loss in AndroidKeyStore while encrypted DataStore entry still exists
            deleteRealKeystoreAliasIfPresent()
            assertFalse(keystoreContainsAlias())

            val unavailableState = repo.bankSendersState.first()
            assertEquals(
                PreferenceReadState.Unavailable(SensitivePreferenceKey.BANK_SENDERS, CryptoError.KeyMissing),
                unavailableState
            )

            // Saving another sensitive preference must NOT silently recreate the Keystore key
            val blockedWrite = repo.saveSpendingAlertThresholds(listOf(5_000_000L))
            assertEquals(
                PreferenceWriteResult.Failure(SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS, CryptoError.KeyMissing),
                blockedWrite
            )
            assertFalse(keystoreContainsAlias())
            assertEquals(savedCiphertext, ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS])

            // Explicit user-confirmed recovery clears locked DataStore entries and allows fresh key generation
            assertEquals(
                RecoveryResult.Success,
                repo.resetUnrecoverableSensitivePreferences(userConfirmed = true)
            )
            assertEquals(PreferenceReadState.Missing(emptyList<String>()), repo.bankSendersState.first())
            assertEquals(ThemeMode.DARK, repo.themeMode.first())

            assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("Mellat")))
            assertTrue(keystoreContainsAlias())
            assertEquals(
                PreferenceReadState.Loaded(listOf("Mellat"), wasLegacyPlaintext = false),
                repo.bankSendersState.first()
            )
        } finally {
            storeFile.delete()
        }
    }
}
