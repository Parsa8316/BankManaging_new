package com.bankmanaging.app.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.bankmanaging.app.model.DefaultSmsPatterns
import com.bankmanaging.app.viewmodel.FinancialDataIntegrity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Regression tests for the unified [SensitivePreferencesSnapshot] stream,
 * verifying atomic consistency across all sensitive preference domains and
 * [SensitivePreferencesSnapshot.pendingKeyCleanup] during writes and recovery.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SensitivePreferencesSnapshotTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class SnapshotTestCipher : SensitiveDataCipher {
        var currentKey: SecretKey? = generateKey()
        var failResetKeyWith: CryptoError? = null

        override fun isEncryptedValue(value: String?): Boolean = AesGcmEnvelope.isEncryptedValue(value)
        override fun hasSupportedEnvelope(value: String?): Boolean = AesGcmEnvelope.hasSupportedEnvelope(value)

        override fun encrypt(plaintext: String, allowCreateKey: Boolean): EncryptResult {
            val k = currentKey ?: if (allowCreateKey) generateKey().also { currentKey = it }
            else return EncryptResult.Failure(CryptoError.KeyMissing)
            return AesGcmEnvelope.encryptWithKey(plaintext, k)
        }

        override fun decrypt(encoded: String): DecryptResult {
            return AesGcmEnvelope.decryptWithKeyProvider(encoded) {
                currentKey?.let { KeyLookupResult.Found(it) }
                    ?: KeyLookupResult.Failure(CryptoError.KeyMissing)
            }
        }

        override fun resetKey(): KeyResetResult {
            val err = failResetKeyWith
            return if (err != null) {
                KeyResetResult.Failure(err)
            } else {
                currentKey = null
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

    private fun TestScope.createDataStore(name: String): DataStore<Preferences> {
        val file = File(tempFolder.root, "$name.preferences_pb")
        return PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { file }
        )
    }

    @Test
    fun allSnapshotFields_originateFromSameEmissionAndAdvanceRevisionMonotonically() = runTest {
        val ds = createDataStore("unified_snapshot_atomic")
        val cipher = SnapshotTestCipher()
        val repo = PreferencesRepository(ds, cipher, Mutex())

        val initial = repo.sensitivePreferencesSnapshot.first()
        assertEquals(0L, initial.configRevision)
        assertFalse(initial.pendingKeyCleanup)
        assertEquals(PreferenceReadState.Missing(emptyList<String>()), initial.bankSenders)
        assertEquals(PreferenceReadState.Missing(DefaultSmsPatterns.allDefaults), initial.smsPatterns)
        assertEquals(PreferenceReadState.Missing(emptySet<Long>()), initial.ignoredTransactionIds)
        assertEquals(PreferenceReadState.Missing(emptyList<Long>()), initial.spendingAlertThresholds)
        assertEquals(PreferenceReadState.Missing(NotifiedAlertState()), initial.notifiedAlertState)

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        val snap1 = repo.sensitivePreferencesSnapshot.first()
        assertEquals(1L, snap1.configRevision)
        assertEquals(PreferenceReadState.Loaded(listOf("BluBank"), false), snap1.bankSenders)
        assertEquals(PreferenceReadState.Missing(emptySet<Long>()), snap1.ignoredTransactionIds)

        assertEquals(PreferenceWriteResult.Success, repo.saveIgnoredTransactionIds(setOf(42L)))
        val snap2 = repo.sensitivePreferencesSnapshot.first()
        assertEquals(2L, snap2.configRevision)
        assertEquals(PreferenceReadState.Loaded(listOf("BluBank"), false), snap2.bankSenders)
        assertEquals(PreferenceReadState.Loaded(setOf(42L), false), snap2.ignoredTransactionIds)
    }

    @Test
    fun recoveryTransition_neverProducesInconsistentMixedStateAndBlocksDuringPendingCleanup() = runTest {
        val ds = createDataStore("unified_snapshot_recovery_transition")
        val cipher = SnapshotTestCipher()
        val repo = PreferencesRepository(ds, cipher, Mutex())

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repo.saveIgnoredTransactionIds(setOf(10L)))
        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val observed = mutableListOf<SensitivePreferencesSnapshot>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            repo.sensitivePreferencesSnapshot.collect { observed.add(it) }
        }

        // Trigger partial recovery (DataStore cleared + pendingKeyCleanup = true, key reset fails)
        cipher.failResetKeyWith = CryptoError.GeneralFailure
        assertEquals(
            RecoveryResult.PartialKeyCleanupFailed(CryptoError.GeneralFailure),
            repo.resetUnrecoverableSensitivePreferences(userConfirmed = true)
        )

        val partialSnapshot = repo.sensitivePreferencesSnapshot.first()
        assertTrue(partialSnapshot.pendingKeyCleanup)
        assertEquals(PreferenceReadState.Missing(emptyList<String>()), partialSnapshot.bankSenders)
        assertEquals(PreferenceReadState.Missing(emptySet<Long>()), partialSnapshot.ignoredTransactionIds)
        assertEquals(PreferenceReadState.Missing(emptyList<Long>()), partialSnapshot.spendingAlertThresholds)

        // Pending cleanup flag IMMEDIATELY blocks SMS sources, financial totals, and alert decisions
        assertTrue(FinancialDataIntegrity.resolveSmsSources(partialSnapshot) is FinancialDataIntegrity.SmsSourceResolution.Blocked)
        assertFalse(FinancialDataIntegrity.canComputeFinancialTotals(partialSnapshot))
        assertTrue(FinancialDataIntegrity.resolveSpendingAlertInputs(partialSnapshot) is FinancialDataIntegrity.SpendingAlertInputsResolution.Blocked)

        // Complete pending key cleanup
        cipher.failResetKeyWith = null
        assertEquals(RecoveryResult.Success, repo.retryPendingKeyCleanup())

        val recoveredSnapshot = repo.sensitivePreferencesSnapshot.first()
        assertFalse(recoveredSnapshot.pendingKeyCleanup)
        assertFalse(recoveredSnapshot.hasAnyUnavailable)
        assertTrue(recoveredSnapshot.configRevision > partialSnapshot.configRevision)
        assertTrue(FinancialDataIntegrity.resolveSmsSources(recoveredSnapshot) is FinancialDataIntegrity.SmsSourceResolution.Ready)
        assertTrue(FinancialDataIntegrity.canComputeFinancialTotals(recoveredSnapshot))

        // Verify NO intermediate emission ever combined pendingKeyCleanup == true with Loaded old preferences
        for (snap in observed) {
            if (snap.pendingKeyCleanup) {
                assertTrue(snap.bankSenders is PreferenceReadState.Missing)
                assertTrue(snap.ignoredTransactionIds is PreferenceReadState.Missing)
                assertTrue(snap.spendingAlertThresholds is PreferenceReadState.Missing)
                assertTrue(snap.notifiedAlertState is PreferenceReadState.Missing)
            }
        }

        collectJob.cancel()
    }

    @Test
    fun missingAndUnavailablePreferences_remainDistinguishableInUnifiedSnapshot() = runTest {
        val ds = createDataStore("unified_snapshot_missing_vs_unavail")
        val cipher = SnapshotTestCipher()
        val repo = PreferencesRepository(ds, cipher, Mutex())

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        // Corrupt ONLY spendingAlertThresholds; leave ignoredTransactionIds genuinely Missing
        ds.updateData { prefs ->
            prefs.toMutablePreferences().apply {
                this[PreferencesRepository.Keys.SPENDING_ALERT_THRESHOLDS] = "enc:v1:!!!bad_base64!!!"
            }
        }

        val snap = repo.sensitivePreferencesSnapshot.first()
        assertEquals(PreferenceReadState.Loaded(listOf("BluBank"), false), snap.bankSenders)
        assertEquals(PreferenceReadState.Missing(emptySet<Long>()), snap.ignoredTransactionIds)
        assertEquals(
            PreferenceReadState.Unavailable(
                SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS,
                CryptoError.MalformedCiphertext
            ),
            snap.spendingAlertThresholds
        )
        assertTrue(snap.hasAnyUnavailable)
        assertEquals(setOf(SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS), snap.unavailableKeys.keys)

        // SMS sources & financial totals remain available while spending alerts are blocked
        assertTrue(FinancialDataIntegrity.resolveSmsSources(snap) is FinancialDataIntegrity.SmsSourceResolution.Ready)
        assertTrue(FinancialDataIntegrity.canComputeFinancialTotals(snap))
        assertTrue(FinancialDataIntegrity.resolveSpendingAlertInputs(snap) is FinancialDataIntegrity.SpendingAlertInputsResolution.Blocked)
    }
}
