package com.bankmanaging.app.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.bankmanaging.app.model.DefaultSmsPatterns
import com.bankmanaging.app.model.SmsPattern
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Unit tests for [PreferencesRepository] using real Jetpack DataStore files and real
 * JCE AES-256-GCM encryption via [AesGcmEnvelope], plus explicit fault injection for
 * missing/invalidated keys and encryption failures.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PreferencesRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * Test cipher backed by real JCE AES-256-GCM ([AesGcmEnvelope]) with controllable
     * key presence, invalidation, and per-call failure injection.
     */
    private class ControllableAesGcmCipher(initialKeyPresent: Boolean = true) : SensitiveDataCipher {
        var currentKey: SecretKey? = if (initialKeyPresent) generateKey() else null
        var keyInvalidated: Boolean = false
        var failEncryptWith: CryptoError? = null
        var failEncryptOnCallNumber: Int? = null
        var encryptCalls: Int = 0
        var keyCreationCount: Int = 0
        var lastAllowCreateKey: Boolean? = null

        override fun isEncryptedValue(value: String?): Boolean = AesGcmEnvelope.isEncryptedValue(value)

        override fun hasSupportedEnvelope(value: String?): Boolean = AesGcmEnvelope.hasSupportedEnvelope(value)

        override fun encrypt(plaintext: String, allowCreateKey: Boolean): EncryptResult {
            encryptCalls++
            lastAllowCreateKey = allowCreateKey

            if (failEncryptOnCallNumber != null && encryptCalls == failEncryptOnCallNumber) {
                return EncryptResult.Failure(failEncryptWith ?: CryptoError.GeneralFailure)
            }
            if (failEncryptOnCallNumber == null && failEncryptWith != null) {
                return EncryptResult.Failure(failEncryptWith!!)
            }
            if (keyInvalidated) {
                return EncryptResult.Failure(CryptoError.KeyPermanentlyInvalidated)
            }

            val key = currentKey ?: if (allowCreateKey) {
                generateKey().also {
                    currentKey = it
                    keyCreationCount++
                }
            } else {
                return EncryptResult.Failure(CryptoError.KeyMissing)
            }
            return AesGcmEnvelope.encryptWithKey(plaintext, key)
        }

        override fun decrypt(encoded: String): DecryptResult {
            return AesGcmEnvelope.decryptWithKeyProvider(encoded) {
                when {
                    keyInvalidated -> KeyLookupResult.Failure(CryptoError.KeyPermanentlyInvalidated)
                    currentKey == null -> KeyLookupResult.Failure(CryptoError.KeyMissing)
                    else -> KeyLookupResult.Found(currentKey!!)
                }
            }
        }

        override fun resetKey(): KeyResetResult {
            currentKey = null
            keyInvalidated = false
            return KeyResetResult.Success
        }

        fun rotateToDifferentKey() {
            currentKey = generateKey()
        }

        companion object {
            fun generateKey(): SecretKey {
                val bytes = ByteArray(32)
                SecureRandom().nextBytes(bytes)
                return SecretKeySpec(bytes, "AES")
            }
        }
    }

    private fun TestScope.createDataStore(name: String): DataStore<Preferences> {
        val file = File(tempFolder.root, "$name.preferences_pb")
        return PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { file }
        )
    }

    @Test
    fun saveAndRead_encryptsAllSensitivePreferencesAndUsesFreshIvs() = runTest {
        val ds = createDataStore("enc_roundtrip")
        val cipher = ControllableAesGcmCipher()
        val repo = PreferencesRepository(ds, cipher)

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank", "+982000400")))
        assertEquals(PreferenceWriteResult.Success, repo.saveIgnoredTransactionIds(setOf(10L, 42L)))
        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(10_000_000L, 5_000_000L)))
        assertEquals(PreferenceWriteResult.Success, repo.saveNotifiedAlertState("1404-08", setOf(5_000_000L)))

        val rawPrefs = ds.data.first()
        val rawSenders1 = rawPrefs[PreferencesRepository.Keys.BANK_SENDERS]!!
        assertTrue(rawSenders1.startsWith(KeystoreCrypto.ENCRYPTED_PREFIX))
        assertFalse(rawSenders1.contains("BluBank"))

        // Saving identical senders again must produce a fresh IV and ciphertext
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank", "+982000400")))
        val rawSenders2 = ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS]!!
        assertNotEquals(rawSenders1, rawSenders2)

        assertEquals(
            PreferenceReadState.Loaded(listOf("BluBank", "+982000400"), wasLegacyPlaintext = false),
            repo.bankSendersState.first()
        )
        assertEquals(
            PreferenceReadState.Loaded(setOf(10L, 42L), wasLegacyPlaintext = false),
            repo.ignoredTransactionIdsState.first()
        )
        assertEquals(
            PreferenceReadState.Loaded(listOf(5_000_000L, 10_000_000L), wasLegacyPlaintext = false),
            repo.spendingAlertThresholdsState.first()
        )
        assertEquals(
            PreferenceReadState.Loaded(NotifiedAlertState("1404-08", setOf(5_000_000L)), wasLegacyPlaintext = false),
            repo.getNotifiedAlertState()
        )
    }

    @Test
    fun missingPreference_isDistinguishableFromDecryptionFailure() = runTest {
        val ds = createDataStore("missing_vs_failed")
        val cipher = ControllableAesGcmCipher()
        val repo = PreferencesRepository(ds, cipher)

        // Fresh store -> Missing (not Unavailable)
        assertEquals(PreferenceReadState.Missing(emptyList<String>()), repo.bankSendersState.first())

        // Write corrupted Base64 encrypted value -> Unavailable(MalformedCiphertext), NOT Missing
        val malformed = "enc:v1:!!!corrupted_base64!!!"
        ds.edit { it[PreferencesRepository.Keys.BANK_SENDERS] = malformed }

        val state = repo.bankSendersState.first()
        assertEquals(
            PreferenceReadState.Unavailable(
                key = SensitivePreferenceKey.BANK_SENDERS,
                error = CryptoError.MalformedCiphertext
            ),
            state
        )
        // Stored ciphertext must remain untouched
        assertEquals(malformed, ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS])
    }

    @Test
    fun invalidEncryptedPayloadsAndUnsupportedFormat_areDetectedAndPreserved() = runTest {
        val ds = createDataStore("invalid_payloads")
        val cipher = ControllableAesGcmCipher()
        val repo = PreferencesRepository(ds, cipher)

        val truncated = KeystoreCrypto.ENCRYPTED_PREFIX + StrictBase64.encode(ByteArray(10) { 7 })
        val futureVersion = "enc:v2:AAAAAAAAAAAAAAAAAAAA"

        ds.edit {
            it[PreferencesRepository.Keys.BANK_SENDERS] = truncated
            it[PreferencesRepository.Keys.SPENDING_ALERT_THRESHOLDS] = futureVersion
        }

        assertEquals(
            PreferenceReadState.Unavailable(SensitivePreferenceKey.BANK_SENDERS, CryptoError.MalformedCiphertext),
            repo.bankSendersState.first()
        )
        assertEquals(
            PreferenceReadState.Unavailable(SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS, CryptoError.UnsupportedFormat),
            repo.spendingAlertThresholdsState.first()
        )
        // Neither value was deleted, reset, or mistaken for plaintext
        val stored = ds.data.first()
        assertEquals(truncated, stored[PreferencesRepository.Keys.BANK_SENDERS])
        assertEquals(futureVersion, stored[PreferencesRepository.Keys.SPENDING_ALERT_THRESHOLDS])
    }

    @Test
    fun aesGcmAuthenticationFailure_isNotTreatedAsMissingAndPreservesCiphertext() = runTest {
        val ds = createDataStore("gcm_auth_fail")
        val cipher = ControllableAesGcmCipher()
        val repo = PreferencesRepository(ds, cipher)

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BankMellat")))
        val originalCiphertext = ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS]!!

        // Replace key with a different key to trigger genuine AEADBadTagException
        cipher.rotateToDifferentKey()

        val readState = repo.bankSendersState.first()
        assertEquals(
            PreferenceReadState.Unavailable(
                key = SensitivePreferenceKey.BANK_SENDERS,
                error = CryptoError.AuthenticationFailed
            ),
            readState
        )
        // Original ciphertext is NOT deleted or replaced
        assertEquals(originalCiphertext, ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS])

        // Attempting to save over an undecryptable key must fail and keep the original ciphertext intact
        val writeAttempt = repo.saveBankSenders(listOf("NewBank"))
        assertEquals(
            PreferenceWriteResult.Failure(SensitivePreferenceKey.BANK_SENDERS, CryptoError.AuthenticationFailed),
            writeAttempt
        )
        assertEquals(originalCiphertext, ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS])
    }

    @Test
    fun missingOrInvalidatedKey_isReportedExplicitlyAndDoesNotAutoRecreateKey() = runTest {
        val ds = createDataStore("missing_key")
        val cipher = ControllableAesGcmCipher()
        val repo = PreferencesRepository(ds, cipher)

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("Saman")))
        val savedCiphertext = ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS]!!

        // Simulate missing Keystore key
        cipher.currentKey = null
        val keyCreationsBefore = cipher.keyCreationCount

        assertEquals(
            PreferenceReadState.Unavailable(SensitivePreferenceKey.BANK_SENDERS, CryptoError.KeyMissing),
            repo.bankSendersState.first()
        )

        // Writing ANOTHER sensitive key while encrypted entries exist must NOT silently generate a new key
        val writeThreshold = repo.saveSpendingAlertThresholds(listOf(5_000_000L))
        assertEquals(
            PreferenceWriteResult.Failure(SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS, CryptoError.KeyMissing),
            writeThreshold
        )
        assertEquals(false, cipher.lastAllowCreateKey)
        assertEquals(keyCreationsBefore, cipher.keyCreationCount)
        assertEquals(savedCiphertext, ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS])

        // Simulate permanently invalidated key
        cipher.keyInvalidated = true
        assertEquals(
            PreferenceReadState.Unavailable(SensitivePreferenceKey.BANK_SENDERS, CryptoError.KeyPermanentlyInvalidated),
            repo.bankSendersState.first()
        )
        assertEquals(savedCiphertext, ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS])
    }

    @Test
    fun failedEncryption_doesNotOverwriteExistingPreferencesOrWritePlaintext() = runTest {
        val ds = createDataStore("failed_encrypt_preserve")
        val cipher = ControllableAesGcmCipher()
        val repo = PreferencesRepository(ds, cipher)

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        val originalEncrypted = ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS]!!

        // Inject encryption failure
        cipher.failEncryptWith = CryptoError.GeneralFailure

        assertEquals(
            PreferenceWriteResult.Failure(SensitivePreferenceKey.BANK_SENDERS, CryptoError.GeneralFailure),
            repo.saveBankSenders(listOf("BluBank", "Mellat"))
        )
        assertEquals(
            PreferenceWriteResult.Failure(SensitivePreferenceKey.SMS_PATTERNS, CryptoError.GeneralFailure),
            repo.saveSmsPatterns(DefaultSmsPatterns.allDefaults)
        )
        assertEquals(
            PreferenceWriteResult.Failure(SensitivePreferenceKey.IGNORED_TRANSACTION_IDS, CryptoError.GeneralFailure),
            repo.saveIgnoredTransactionIds(setOf(99L))
        )
        assertEquals(
            PreferenceWriteResult.Failure(SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS, CryptoError.GeneralFailure),
            repo.saveSpendingAlertThresholds(listOf(2_000_000L))
        )
        assertEquals(
            PreferenceWriteResult.Failure(SensitivePreferenceKey.NOTIFIED_ALERT_STATE, CryptoError.GeneralFailure),
            repo.saveNotifiedAlertState("1404-08", setOf(2_000_000L))
        )

        val stored = ds.data.first()
        assertEquals(originalEncrypted, stored[PreferencesRepository.Keys.BANK_SENDERS])
        assertNull(stored[PreferencesRepository.Keys.IGNORED_TX_IDS])
        assertNull(stored[PreferencesRepository.Keys.SPENDING_ALERT_THRESHOLDS])
        assertNull(stored[PreferencesRepository.Keys.NOTIFIED_MONTH_KEY])
    }

    @Test
    fun legacyPlaintextMigration_succeedsScrubsCustomSamplesAndIsIdempotent() = runTest {
        val ds = createDataStore("legacy_migration_ok")
        val cipher = ControllableAesGcmCipher(initialKeyPresent = false)
        val repo = PreferencesRepository(ds, cipher)

        val customPattern = SmsPattern(
            id = "custom_1",
            name = "بانک سفارشی",
            isBuiltIn = false,
            sampleSms = "شماره حساب 123456 مبلغ 9,000,000 ریال"
        )
        val legacyPatternsJson = json.encodeToString(listOf(customPattern, DefaultSmsPatterns.bluBank))

        ds.edit {
            it[PreferencesRepository.Keys.BANK_SENDERS] = json.encodeToString(listOf("BluBank", "BMI"))
            it[PreferencesRepository.Keys.SMS_PATTERNS] = legacyPatternsJson
            it[PreferencesRepository.Keys.SPENDING_ALERT_THRESHOLDS] = json.encodeToString(listOf(5_000_000L))
            it[PreferencesRepository.Keys.NOTIFIED_MONTH_KEY] = "1404-08"
        }

        // Before migration, legacy plaintext values are still readable
        val preMigrationSenders = repo.bankSendersState.first()
        assertEquals(PreferenceReadState.Loaded(listOf("BluBank", "BMI"), wasLegacyPlaintext = true), preMigrationSenders)

        // Run migration
        val result1 = repo.migrateLegacySensitivePrefsIfNeeded()
        assertEquals(MigrationResult.Migrated(4), result1)

        val afterFirst = ds.data.first()
        val encSenders1 = afterFirst[PreferencesRepository.Keys.BANK_SENDERS]!!
        val encPatterns1 = afterFirst[PreferencesRepository.Keys.SMS_PATTERNS]!!
        assertTrue(encSenders1.startsWith(KeystoreCrypto.ENCRYPTED_PREFIX))
        assertTrue(encPatterns1.startsWith(KeystoreCrypto.ENCRYPTED_PREFIX))

        // Verify decrypted values & that custom sampleSms was scrubbed
        val loadedPatterns = (repo.smsPatternsState.first() as PreferenceReadState.Loaded).value
        val migratedCustom = loadedPatterns.first { it.id == "custom_1" }
        assertEquals("", migratedCustom.sampleSms)

        // Repeated migration must be a no-op and must NOT re-encrypt already encrypted values
        val encryptCallsBeforeSecondRun = cipher.encryptCalls
        val result2 = repo.migrateLegacySensitivePrefsIfNeeded()
        assertEquals(MigrationResult.NotNeeded, result2)
        assertEquals(encryptCallsBeforeSecondRun, cipher.encryptCalls)
        assertEquals(encSenders1, ds.data.first()[PreferencesRepository.Keys.BANK_SENDERS])
        assertEquals(encPatterns1, ds.data.first()[PreferencesRepository.Keys.SMS_PATTERNS])
    }

    @Test
    fun failedMigration_isAtomicAndPreservesAllOriginalPlaintextValues() = runTest {
        val ds = createDataStore("legacy_migration_fail")
        val cipher = ControllableAesGcmCipher()
        // Fail on the 2nd encryption call so a non-atomic implementation would partially overwrite key #1
        cipher.failEncryptOnCallNumber = 2
        cipher.failEncryptWith = CryptoError.GeneralFailure

        val repo = PreferencesRepository(ds, cipher)
        val rawSenders = json.encodeToString(listOf("BluBank"))
        val rawThresholds = json.encodeToString(listOf(10_000_000L))

        ds.edit {
            it[PreferencesRepository.Keys.BANK_SENDERS] = rawSenders
            it[PreferencesRepository.Keys.SPENDING_ALERT_THRESHOLDS] = rawThresholds
        }

        val result = repo.migrateLegacySensitivePrefsIfNeeded()
        assertTrue(result is MigrationResult.Failed)
        val failed = result as MigrationResult.Failed
        assertEquals(2, failed.preservedPlaintextCount)
        assertEquals(CryptoError.GeneralFailure, failed.failedKeys[SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS])

        // Both original plaintext values must remain completely unchanged
        val stored = ds.data.first()
        assertEquals(rawSenders, stored[PreferencesRepository.Keys.BANK_SENDERS])
        assertEquals(rawThresholds, stored[PreferencesRepository.Keys.SPENDING_ALERT_THRESHOLDS])
    }

    @Test
    fun backgroundSnapshot_reportsUnavailableWhenEncryptedDataCannotBeDecrypted() = runTest {
        val ds = createDataStore("bg_snapshot_unavailable")
        val cipher = ControllableAesGcmCipher()
        val repo = PreferencesRepository(ds, cipher)

        repo.setSpendingAlertsEnabled(true)
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        cipher.currentKey = null

        val snapshotResult = repo.getBackgroundAlertSnapshot()
        assertTrue(snapshotResult is BackgroundAlertSnapshotResult.Unavailable)
        val unavailable = (snapshotResult as BackgroundAlertSnapshotResult.Unavailable).unavailableKeys
        assertEquals(CryptoError.KeyMissing, unavailable[SensitivePreferenceKey.BANK_SENDERS])
        assertEquals(CryptoError.KeyMissing, unavailable[SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS])
    }

    @Test
    fun explicitControlledReset_clearsLockedSensitivePrefsAndPreservesUiPrefs() = runTest {
        val ds = createDataStore("controlled_reset")
        val cipher = ControllableAesGcmCipher()
        val repo = PreferencesRepository(ds, cipher)

        repo.setThemeMode(ThemeMode.DARK)
        repo.setUsePersianDigits(false)
        repo.setSpendingAlertsEnabled(true)
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))

        // Simulate unrecoverable invalidated key
        cipher.keyInvalidated = true
        assertTrue(repo.bankSendersState.first() is PreferenceReadState.Unavailable)

        // Explicit user-confirmed reset clears locked sensitive entries & resets key
        assertEquals(
            RecoveryResult.Success,
            repo.resetUnrecoverableSensitivePreferences(userConfirmed = true)
        )
        assertEquals(PreferenceReadState.Missing(emptyList<String>()), repo.bankSendersState.first())

        // Ordinary UI settings are preserved
        assertEquals(ThemeMode.DARK, repo.themeMode.first())
        assertEquals(false, repo.usePersianDigits.first())
        assertEquals(true, repo.spendingAlertsEnabled.first())

        // Fresh encrypted saves now work cleanly with a newly created key
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("Mellat")))
        assertNotNull(cipher.currentKey)
        assertEquals(
            PreferenceReadState.Loaded(listOf("Mellat"), wasLegacyPlaintext = false),
            repo.bankSendersState.first()
        )
    }
}
