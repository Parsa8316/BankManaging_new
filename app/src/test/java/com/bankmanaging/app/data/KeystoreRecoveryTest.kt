package com.bankmanaging.app.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Regression tests for safe Keystore recovery sequencing, failure isolation,
 * partial-recovery retry, confirmation enforcement, cross-instance concurrency
 * serialization, and simulated process interruption.
 *
 * Uses real Jetpack DataStore files and real JCE AES-256-GCM encryption via
 * [AesGcmEnvelope], with fault injection on DataStore and cipher operations.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeystoreRecoveryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FaultInjectingDataStore(
        private val delegate: DataStore<Preferences>,
        private val events: MutableList<String> = mutableListOf()
    ) : DataStore<Preferences> {

        var failNextUpdateWithIoException: Boolean = false
        var updateCalls: Int = 0
        var beforeUpdateHook: (suspend (Int) -> Unit)? = null

        override val data: Flow<Preferences>
            get() = delegate.data

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            updateCalls++
            val callIndex = updateCalls
            beforeUpdateHook?.invoke(callIndex)
            if (failNextUpdateWithIoException) {
                failNextUpdateWithIoException = false
                events.add("datastore_update_failed")
                throw IOException("Simulated DataStore write failure")
            }
            val updated = delegate.updateData(transform)
            events.add("datastore_update_ok")
            return updated
        }
    }

    private class OrderedFaultCipher(
        private val events: MutableList<String> = mutableListOf(),
        initialKeyPresent: Boolean = true
    ) : SensitiveDataCipher {

        var currentKey: SecretKey? = if (initialKeyPresent) generateKey() else null
        var keyInvalidated: Boolean = false
        var failPreflightWith: CryptoError? = null
        var failResetKeyWith: CryptoError? = null
        var preflightCalls: Int = 0
        var resetKeyCalls: Int = 0

        override fun isEncryptedValue(value: String?): Boolean = AesGcmEnvelope.isEncryptedValue(value)

        override fun hasSupportedEnvelope(value: String?): Boolean = AesGcmEnvelope.hasSupportedEnvelope(value)

        override fun encrypt(plaintext: String, allowCreateKey: Boolean): EncryptResult {
            if (keyInvalidated) return EncryptResult.Failure(CryptoError.KeyPermanentlyInvalidated)
            val key = currentKey ?: if (allowCreateKey) {
                generateKey().also { currentKey = it }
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

        override fun checkKeystoreAccessibleForCleanup(): KeyResetResult {
            preflightCalls++
            val err = failPreflightWith
            return if (err != null) {
                events.add("keystore_preflight_failed")
                KeyResetResult.Failure(err)
            } else {
                events.add("keystore_preflight_ok")
                KeyResetResult.Success
            }
        }

        override fun resetKey(): KeyResetResult {
            resetKeyCalls++
            val err = failResetKeyWith
            return if (err != null) {
                events.add("keystore_reset_failed")
                KeyResetResult.Failure(err)
            } else {
                currentKey = null
                keyInvalidated = false
                events.add("keystore_reset_ok")
                KeyResetResult.Success
            }
        }

        companion object {
            fun generateKey(): SecretKey {
                val bytes = ByteArray(32)
                SecureRandom().nextBytes(bytes)
                return SecretKeySpec(bytes, "AES")
            }
        }
    }

    private fun TestScope.createRawDataStore(name: String): DataStore<Preferences> {
        val file = File(tempFolder.root, "$name.preferences_pb")
        return PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { file }
        )
    }

    @Test
    fun successfulRecovery_clearsDataStoreBeforeDeletingKeyAndPreservesUiPrefs() = runTest {
        val events = mutableListOf<String>()
        val rawDs = createRawDataStore("recovery_order_ok")
        val ds = FaultInjectingDataStore(rawDs, events)
        val cipher = OrderedFaultCipher(events)
        val repo = PreferencesRepository(ds, cipher, Mutex())

        repo.setThemeMode(ThemeMode.DARK)
        repo.setUsePersianDigits(false)
        repo.setSpendingAlertsEnabled(true)
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repo.saveIgnoredTransactionIds(setOf(7L)))
        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(5_000_000L)))
        assertEquals(PreferenceWriteResult.Success, repo.saveNotifiedAlertState("1404-08", setOf(5_000_000L)))

        cipher.keyInvalidated = true
        events.clear()

        val result = repo.resetUnrecoverableSensitivePreferences(userConfirmed = true)
        assertEquals(RecoveryResult.Success, result)

        // Exact order: preflight -> DataStore clear (+pending flag) -> Keystore key reset -> clear pending flag
        assertEquals(
            listOf(
                "keystore_preflight_ok",
                "datastore_update_ok",
                "keystore_reset_ok",
                "datastore_update_ok"
            ),
            events
        )
        assertFalse(repo.pendingKeyCleanup.first())
        assertEquals(PreferenceReadState.Missing(emptyList<String>()), repo.bankSendersState.first())
        assertEquals(PreferenceReadState.Missing(emptySet<Long>()), repo.ignoredTransactionIdsState.first())
        assertEquals(PreferenceReadState.Missing(emptyList<Long>()), repo.spendingAlertThresholdsState.first())
        assertEquals(PreferenceReadState.Missing(NotifiedAlertState()), repo.getNotifiedAlertState())

        // Ordinary UI preferences must be preserved untouched
        assertEquals(ThemeMode.DARK, repo.themeMode.first())
        assertEquals(false, repo.usePersianDigits.first())
        assertEquals(true, repo.spendingAlertsEnabled.first())
    }

    @Test
    fun dataStoreFailureDuringRecovery_doesNotDeleteKeyAndPreservesOriginalEncryptedValues() = runTest {
        val events = mutableListOf<String>()
        val rawDs = createRawDataStore("recovery_ds_fail")
        val ds = FaultInjectingDataStore(rawDs, events)
        val cipher = OrderedFaultCipher(events)
        val repo = PreferencesRepository(ds, cipher, Mutex())

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank", "Saman")))
        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(8_000_000L)))
        val originalSenders = rawDs.data.first()[PreferencesRepository.Keys.BANK_SENDERS]!!
        val originalThresholds = rawDs.data.first()[PreferencesRepository.Keys.SPENDING_ALERT_THRESHOLDS]!!
        val originalKey = cipher.currentKey!!

        // Inject DataStore write failure during recovery
        events.clear()
        ds.failNextUpdateWithIoException = true

        val result = repo.resetUnrecoverableSensitivePreferences(userConfirmed = true)
        assertEquals(RecoveryResult.DataStoreClearFailed, result)

        // Keystore key MUST NOT be deleted
        assertEquals(0, cipher.resetKeyCalls)
        assertEquals(originalKey, cipher.currentKey)
        assertEquals(listOf("keystore_preflight_ok", "datastore_update_failed"), events)

        // Original encrypted preferences must remain completely intact and still decryptable
        val stored = rawDs.data.first()
        assertEquals(originalSenders, stored[PreferencesRepository.Keys.BANK_SENDERS])
        assertEquals(originalThresholds, stored[PreferencesRepository.Keys.SPENDING_ALERT_THRESHOLDS])
        assertNull(stored[PreferencesRepository.Keys.RECOVERY_KEY_CLEANUP_PENDING])
        assertEquals(
            PreferenceReadState.Loaded(listOf("BluBank", "Saman"), wasLegacyPlaintext = false),
            repo.bankSendersState.first()
        )
    }

    @Test
    fun keystoreFailureBeforeClear_preservesDataStoreAndReportsPreflightFailure() = runTest {
        val events = mutableListOf<String>()
        val rawDs = createRawDataStore("recovery_preflight_fail")
        val ds = FaultInjectingDataStore(rawDs, events)
        val cipher = OrderedFaultCipher(events)
        val repo = PreferencesRepository(ds, cipher, Mutex())

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BankMellat")))
        val originalSenders = rawDs.data.first()[PreferencesRepository.Keys.BANK_SENDERS]!!
        val updatesBefore = ds.updateCalls

        cipher.failPreflightWith = CryptoError.GeneralFailure
        events.clear()

        val result = repo.resetUnrecoverableSensitivePreferences(userConfirmed = true)
        assertEquals(RecoveryResult.KeystoreUnavailableBeforeClear(CryptoError.GeneralFailure), result)

        // Neither DataStore nor Keystore delete was touched
        assertEquals(updatesBefore, ds.updateCalls)
        assertEquals(0, cipher.resetKeyCalls)
        assertEquals(listOf("keystore_preflight_failed"), events)
        assertEquals(originalSenders, rawDs.data.first()[PreferencesRepository.Keys.BANK_SENDERS])
        assertFalse(repo.pendingKeyCleanup.first())
    }

    @Test
    fun keystoreCleanupFailureAfterDataStoreClear_marksPartialRecoveryAndBlocksWrites() = runTest {
        val events = mutableListOf<String>()
        val rawDs = createRawDataStore("recovery_partial_fail")
        val ds = FaultInjectingDataStore(rawDs, events)
        val cipher = OrderedFaultCipher(events)
        val repo = PreferencesRepository(ds, cipher, Mutex())

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        cipher.failResetKeyWith = CryptoError.GeneralFailure
        events.clear()

        val result = repo.resetUnrecoverableSensitivePreferences(userConfirmed = true)
        assertEquals(RecoveryResult.PartialKeyCleanupFailed(CryptoError.GeneralFailure), result)

        // Sensitive entries are cleared, pending flag is persisted, and writes/migrations/snapshots are blocked
        assertTrue(repo.pendingKeyCleanup.first())
        assertNull(rawDs.data.first()[PreferencesRepository.Keys.BANK_SENDERS])

        assertEquals(
            PreferenceWriteResult.Failure(SensitivePreferenceKey.BANK_SENDERS, CryptoError.RecoveryPending),
            repo.saveBankSenders(listOf("NewBank"))
        )
        assertEquals(
            PreferenceWriteResult.Failure(SensitivePreferenceKey.NOTIFIED_ALERT_STATE, CryptoError.RecoveryPending),
            repo.saveNotifiedAlertState("1404-09", setOf(1_000_000L))
        )
        val bgSnapshot = repo.getBackgroundAlertSnapshot()
        assertTrue(bgSnapshot is BackgroundAlertSnapshotResult.Unavailable)
        assertEquals(
            CryptoError.RecoveryPending,
            (bgSnapshot as BackgroundAlertSnapshotResult.Unavailable).unavailableKeys[SensitivePreferenceKey.BANK_SENDERS]
        )
        val migration = repo.migrateLegacySensitivePrefsIfNeeded()
        assertTrue(migration is MigrationResult.Failed)
        assertEquals(
            CryptoError.RecoveryPending,
            (migration as MigrationResult.Failed).failedKeys[SensitivePreferenceKey.BANK_SENDERS]
        )
    }

    @Test
    fun retryingPartialRecovery_isSafeAndIdempotent() = runTest {
        val rawDs = createRawDataStore("recovery_retry_idempotent")
        val ds = FaultInjectingDataStore(rawDs)
        val cipher = OrderedFaultCipher()
        val repo = PreferencesRepository(ds, cipher, Mutex())

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        cipher.failResetKeyWith = CryptoError.GeneralFailure

        assertEquals(
            RecoveryResult.PartialKeyCleanupFailed(CryptoError.GeneralFailure),
            repo.resetUnrecoverableSensitivePreferences(userConfirmed = true)
        )
        assertTrue(repo.pendingKeyCleanup.first())

        // Retry still fails while Keystore remains broken -> stays in partial state cleanly
        assertEquals(
            RecoveryResult.PartialKeyCleanupFailed(CryptoError.GeneralFailure),
            repo.retryPendingKeyCleanup()
        )
        assertTrue(repo.pendingKeyCleanup.first())

        // Keystore becomes healthy -> retry completes cleanup and clears pending flag
        cipher.failResetKeyWith = null
        assertEquals(RecoveryResult.Success, repo.retryPendingKeyCleanup())
        assertFalse(repo.pendingKeyCleanup.first())

        // Second retry when nothing is pending is an idempotent no-op without deleting newly created keys
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("FreshBank")))
        val freshKey = cipher.currentKey
        assertNotNull(freshKey)
        val resetsBeforeNoop = cipher.resetKeyCalls

        assertEquals(RecoveryResult.Success, repo.retryPendingKeyCleanup())
        assertEquals(resetsBeforeNoop, cipher.resetKeyCalls)
        assertEquals(freshKey, cipher.currentKey)
        assertEquals(
            PreferenceReadState.Loaded(listOf("FreshBank"), wasLegacyPlaintext = false),
            repo.bankSendersState.first()
        )
    }

    @Test
    fun recoveryWithoutExplicitConfirmation_isRefusedWithoutAnyChanges() = runTest {
        val rawDs = createRawDataStore("recovery_no_confirm")
        val ds = FaultInjectingDataStore(rawDs)
        val cipher = OrderedFaultCipher()
        val repo = PreferencesRepository(ds, cipher, Mutex())

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        val originalCiphertext = rawDs.data.first()[PreferencesRepository.Keys.BANK_SENDERS]!!
        val originalKey = cipher.currentKey!!
        val updatesBefore = ds.updateCalls

        val result = repo.resetUnrecoverableSensitivePreferences(userConfirmed = false)
        assertEquals(RecoveryResult.ConfirmationRequired, result)

        assertEquals(updatesBefore, ds.updateCalls)
        assertEquals(0, cipher.preflightCalls)
        assertEquals(0, cipher.resetKeyCalls)
        assertEquals(originalKey, cipher.currentKey)
        assertEquals(originalCiphertext, rawDs.data.first()[PreferencesRepository.Keys.BANK_SENDERS])
        assertFalse(repo.pendingKeyCleanup.first())
    }

    @Test
    fun concurrentForegroundWriteAndRecovery_areSerializedWithoutRace() = runTest {
        val rawDs = createRawDataStore("recovery_concurrent_fg")
        val ds = FaultInjectingDataStore(rawDs)
        val cipher = OrderedFaultCipher()
        val sharedMutex = Mutex()
        val repo = PreferencesRepository(ds, cipher, sharedMutex)

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("InitialBank")))

        val enteredRecoveryEdit = CompletableDeferred<Unit>()
        val allowRecoveryToFinish = CompletableDeferred<Unit>()
        val recoveryEditCallNumber = ds.updateCalls + 1

        ds.beforeUpdateHook = { callIdx ->
            if (callIdx == recoveryEditCallNumber) {
                enteredRecoveryEdit.complete(Unit)
                allowRecoveryToFinish.await()
            }
        }

        val recoveryJob = async { repo.resetUnrecoverableSensitivePreferences(userConfirmed = true) }
        enteredRecoveryEdit.await()

        // Launch a concurrent foreground write while recovery holds the shared mutex
        val concurrentWriteJob = async { repo.saveBankSenders(listOf("PostRecoveryBank")) }
        // Confirm write has not bypassed the mutex
        assertFalse(concurrentWriteJob.isCompleted)

        // Release recovery -> recovery finishes completely BEFORE the write runs
        allowRecoveryToFinish.complete(Unit)
        assertEquals(RecoveryResult.Success, recoveryJob.await())
        assertEquals(PreferenceWriteResult.Success, concurrentWriteJob.await())

        // The post-recovery write must be encrypted with a freshly created key and remain intact
        assertFalse(repo.pendingKeyCleanup.first())
        assertEquals(
            PreferenceReadState.Loaded(listOf("PostRecoveryBank"), wasLegacyPlaintext = false),
            repo.bankSendersState.first()
        )
    }

    @Test
    fun concurrentBackgroundSmsAlertWriteAndRecovery_areSerializedAcrossInstances() = runTest {
        val rawDs = createRawDataStore("recovery_concurrent_bg")
        val ds = FaultInjectingDataStore(rawDs)
        val cipher = OrderedFaultCipher()
        val sharedMutex = Mutex()

        // Two distinct PreferencesRepository instances sharing the process mutex
        // (simulating BankViewModel + SmsAlertReceiver)
        val foregroundRepo = PreferencesRepository(ds, cipher, sharedMutex)
        val backgroundReceiverRepo = PreferencesRepository(ds, cipher, sharedMutex)

        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveBankSenders(listOf("BluBank")))

        val enteredRecoveryEdit = CompletableDeferred<Unit>()
        val allowRecoveryToFinish = CompletableDeferred<Unit>()
        val recoveryEditCallNumber = ds.updateCalls + 1

        ds.beforeUpdateHook = { callIdx ->
            if (callIdx == recoveryEditCallNumber) {
                enteredRecoveryEdit.complete(Unit)
                allowRecoveryToFinish.await()
            }
        }

        // Inject partial failure so recovery leaves pendingKeyCleanup = true
        cipher.failResetKeyWith = CryptoError.GeneralFailure

        val recoveryJob = async { foregroundRepo.resetUnrecoverableSensitivePreferences(userConfirmed = true) }
        enteredRecoveryEdit.await()

        // Background receiver attempts to save alert state concurrently during recovery
        val bgWriteJob = async {
            backgroundReceiverRepo.saveNotifiedAlertState("1404-09", setOf(5_000_000L))
        }
        assertFalse(bgWriteJob.isCompleted)

        allowRecoveryToFinish.complete(Unit)
        assertEquals(RecoveryResult.PartialKeyCleanupFailed(CryptoError.GeneralFailure), recoveryJob.await())

        // Background write runs AFTER recovery releases mutex and sees pendingKeyCleanup == true -> safely rejected
        assertEquals(
            PreferenceWriteResult.Failure(
                key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                error = CryptoError.RecoveryPending
            ),
            bgWriteJob.await()
        )
        assertNull(rawDs.data.first()[PreferencesRepository.Keys.NOTIFIED_MONTH_KEY])
    }

    @Test
    fun processInterruptionBetweenDataStoreClearAndKeyCleanup_recoversSafelyOnRestart() = runTest {
        val rawDs = createRawDataStore("recovery_process_interruption")
        val cipher = OrderedFaultCipher()

        // Simulate app process killed right after atomic DataStore clear + pending flag commit
        // (before Keystore deleteEntry could run)
        rawDs.edit { prefs ->
            prefs[PreferencesRepository.Keys.THEME_MODE] = ThemeMode.LIGHT.name
            prefs[PreferencesRepository.Keys.RECOVERY_KEY_CLEANUP_PENDING] = true
        }
        assertNotNull(cipher.currentKey)

        // New process starts with a fresh PreferencesRepository instance over the same DataStore
        val restartedRepo = PreferencesRepository(rawDs, cipher, Mutex())
        assertTrue(restartedRepo.pendingKeyCleanup.first())

        // Writes and background alert evaluation stay blocked until cleanup completes
        assertEquals(
            PreferenceWriteResult.Failure(SensitivePreferenceKey.BANK_SENDERS, CryptoError.RecoveryPending),
            restartedRepo.saveBankSenders(listOf("BluBank"))
        )
        assertTrue(restartedRepo.getBackgroundAlertSnapshot() is BackgroundAlertSnapshotResult.Unavailable)

        // Completing pending cleanup removes the old key, clears the pending flag, and restores normal writes
        assertEquals(RecoveryResult.Success, restartedRepo.retryPendingKeyCleanup())
        assertEquals(1, cipher.resetKeyCalls)
        assertFalse(restartedRepo.pendingKeyCleanup.first())
        assertEquals(ThemeMode.LIGHT, restartedRepo.themeMode.first())

        assertEquals(PreferenceWriteResult.Success, restartedRepo.saveBankSenders(listOf("BluBank")))
        assertEquals(
            PreferenceReadState.Loaded(listOf("BluBank"), wasLegacyPlaintext = false),
            restartedRepo.bankSendersState.first()
        )
    }
}
