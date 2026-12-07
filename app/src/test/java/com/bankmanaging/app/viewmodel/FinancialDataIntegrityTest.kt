package com.bankmanaging.app.viewmodel

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.bankmanaging.app.data.AesGcmEnvelope
import com.bankmanaging.app.data.BackgroundAlertSnapshotResult
import com.bankmanaging.app.data.CryptoError
import com.bankmanaging.app.data.DecryptResult
import com.bankmanaging.app.data.EncryptResult
import com.bankmanaging.app.data.KeyLookupResult
import com.bankmanaging.app.data.KeyResetResult
import com.bankmanaging.app.data.NotifiedAlertState
import com.bankmanaging.app.data.PreferenceReadState
import com.bankmanaging.app.data.PreferenceWriteResult
import com.bankmanaging.app.data.PreferencesRepository
import com.bankmanaging.app.data.SensitiveDataCipher
import com.bankmanaging.app.data.SensitivePreferenceKey
import com.bankmanaging.app.model.DefaultSmsPatterns
import com.bankmanaging.app.model.TransactionFilter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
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
 * Regression tests guaranteeing financial calculations, SMS classification,
 * Dashboard empty-state presentation, and background spending alerts never
 * silently fall back to defaults when encrypted preferences are unavailable.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FinancialDataIntegrityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class TestCipher : SensitiveDataCipher {
        var key: SecretKey? = generateKey()
        var failEncrypt: CryptoError? = null

        override fun isEncryptedValue(value: String?): Boolean = AesGcmEnvelope.isEncryptedValue(value)
        override fun hasSupportedEnvelope(value: String?): Boolean = AesGcmEnvelope.hasSupportedEnvelope(value)

        override fun encrypt(plaintext: String, allowCreateKey: Boolean): EncryptResult {
            failEncrypt?.let { return EncryptResult.Failure(it) }
            val k = key ?: if (allowCreateKey) generateKey().also { key = it }
            else return EncryptResult.Failure(CryptoError.KeyMissing)
            return AesGcmEnvelope.encryptWithKey(plaintext, k)
        }

        override fun decrypt(encoded: String): DecryptResult {
            return AesGcmEnvelope.decryptWithKeyProvider(encoded) {
                key?.let { KeyLookupResult.Found(it) } ?: KeyLookupResult.Failure(CryptoError.KeyMissing)
            }
        }

        override fun resetKey(): KeyResetResult {
            key = null
            return KeyResetResult.Success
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
    fun missingSendersAndPatterns_legitimatelyUseDefaultsOnFirstRun() {
        val resolution = FinancialDataIntegrity.resolveSmsSources(
            sendersState = PreferenceReadState.Missing(emptyList()),
            patternsState = PreferenceReadState.Missing(DefaultSmsPatterns.allDefaults)
        )

        assertTrue(resolution is FinancialDataIntegrity.SmsSourceResolution.Ready)
        val ready = resolution as FinancialDataIntegrity.SmsSourceResolution.Ready
        assertEquals(emptyList<String>(), ready.bankSenders)
        assertEquals(DefaultSmsPatterns.allDefaults, ready.smsPatterns)
        assertTrue(
            FinancialDataIntegrity.canComputeFinancialTotals(
                sendersState = PreferenceReadState.Missing(emptyList()),
                patternsState = PreferenceReadState.Missing(DefaultSmsPatterns.allDefaults),
                ignoredIdsState = PreferenceReadState.Missing(emptySet())
            )
        )
    }

    @Test
    fun unavailableSenders_blockSmsProcessingAndFinancialTotals() {
        val sendersUnavailable = PreferenceReadState.Unavailable(
            key = SensitivePreferenceKey.BANK_SENDERS,
            error = CryptoError.KeyPermanentlyInvalidated
        )
        val patternsLoaded = PreferenceReadState.Loaded(DefaultSmsPatterns.allDefaults)

        val resolution = FinancialDataIntegrity.resolveSmsSources(
            sendersState = sendersUnavailable,
            patternsState = patternsLoaded
        )
        assertTrue(resolution is FinancialDataIntegrity.SmsSourceResolution.Blocked)
        val blocked = resolution as FinancialDataIntegrity.SmsSourceResolution.Blocked
        assertEquals(CryptoError.KeyPermanentlyInvalidated, blocked.unavailableKeys[SensitivePreferenceKey.BANK_SENDERS])

        assertFalse(
            FinancialDataIntegrity.canComputeFinancialTotals(
                sendersState = sendersUnavailable,
                patternsState = patternsLoaded,
                ignoredIdsState = PreferenceReadState.Missing(emptySet())
            )
        )
    }

    @Test
    fun unavailablePatterns_blockSmsProcessingAndNeverFallBackToBuiltInDefaults() {
        val sendersLoaded = PreferenceReadState.Loaded(listOf("BluBank"))
        val patternsUnavailable = PreferenceReadState.Unavailable(
            key = SensitivePreferenceKey.SMS_PATTERNS,
            error = CryptoError.AuthenticationFailed
        )

        val resolution = FinancialDataIntegrity.resolveSmsSources(
            sendersState = sendersLoaded,
            patternsState = patternsUnavailable
        )
        assertTrue(resolution is FinancialDataIntegrity.SmsSourceResolution.Blocked)
        val blocked = resolution as FinancialDataIntegrity.SmsSourceResolution.Blocked
        assertEquals(CryptoError.AuthenticationFailed, blocked.unavailableKeys[SensitivePreferenceKey.SMS_PATTERNS])

        assertFalse(
            FinancialDataIntegrity.canComputeFinancialTotals(
                sendersState = sendersLoaded,
                patternsState = patternsUnavailable,
                ignoredIdsState = PreferenceReadState.Missing(emptySet())
            )
        )
    }

    @Test
    fun unavailableIgnoredIds_preventValidFinancialTotalsCalculation() {
        val ignoredUnavailable = PreferenceReadState.Unavailable(
            key = SensitivePreferenceKey.IGNORED_TRANSACTION_IDS,
            error = CryptoError.KeyMissing
        )

        val ignoredRes = FinancialDataIntegrity.resolveIgnoredIds(ignoredUnavailable)
        assertEquals(
            FinancialDataIntegrity.IgnoredIdsResolution.Unavailable(CryptoError.KeyMissing),
            ignoredRes
        )

        assertFalse(
            FinancialDataIntegrity.canComputeFinancialTotals(
                sendersState = PreferenceReadState.Loaded(listOf("BluBank")),
                patternsState = PreferenceReadState.Loaded(DefaultSmsPatterns.allDefaults),
                ignoredIdsState = ignoredUnavailable
            )
        )
    }

    @Test
    fun unavailableThresholdsOrNotifiedHistory_blockSpendingAlertEvaluation() {
        val readySenders = PreferenceReadState.Loaded(listOf("BluBank"))
        val readyPatterns = PreferenceReadState.Loaded(DefaultSmsPatterns.allDefaults)
        val readyIgnored = PreferenceReadState.Loaded(setOf(1L))
        val readyThresholds = PreferenceReadState.Loaded(listOf(5_000_000L))
        val readyNotified = PreferenceReadState.Loaded(NotifiedAlertState("1404-08", setOf(2_000_000L)))

        // All 5 readable -> Ready
        val ok = FinancialDataIntegrity.resolveSpendingAlertInputs(
            sendersState = readySenders,
            patternsState = readyPatterns,
            ignoredIdsState = readyIgnored,
            thresholdsState = readyThresholds,
            notifiedState = readyNotified
        )
        assertTrue(ok is FinancialDataIntegrity.SpendingAlertInputsResolution.Ready)

        // Unavailable thresholds -> Blocked
        val blockedThresholds = FinancialDataIntegrity.resolveSpendingAlertInputs(
            sendersState = readySenders,
            patternsState = readyPatterns,
            ignoredIdsState = readyIgnored,
            thresholdsState = PreferenceReadState.Unavailable(
                SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS,
                CryptoError.AuthenticationFailed
            ),
            notifiedState = readyNotified
        )
        assertTrue(blockedThresholds is FinancialDataIntegrity.SpendingAlertInputsResolution.Blocked)
        assertEquals(
            CryptoError.AuthenticationFailed,
            (blockedThresholds as FinancialDataIntegrity.SpendingAlertInputsResolution.Blocked)
                .unavailableKeys[SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS]
        )

        // Unavailable notified alert state -> Blocked
        val blockedNotified = FinancialDataIntegrity.resolveSpendingAlertInputs(
            sendersState = readySenders,
            patternsState = readyPatterns,
            ignoredIdsState = readyIgnored,
            thresholdsState = readyThresholds,
            notifiedState = PreferenceReadState.Unavailable(
                SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                CryptoError.KeyMissing
            )
        )
        assertTrue(blockedNotified is FinancialDataIntegrity.SpendingAlertInputsResolution.Blocked)
        assertEquals(
            CryptoError.KeyMissing,
            (blockedNotified as FinancialDataIntegrity.SpendingAlertInputsResolution.Blocked)
                .unavailableKeys[SensitivePreferenceKey.NOTIFIED_ALERT_STATE]
        )

        // Unavailable ignored IDs -> Blocked (cannot evaluate monthly spend accurately)
        val blockedIgnored = FinancialDataIntegrity.resolveSpendingAlertInputs(
            sendersState = readySenders,
            patternsState = readyPatterns,
            ignoredIdsState = PreferenceReadState.Unavailable(
                SensitivePreferenceKey.IGNORED_TRANSACTION_IDS,
                CryptoError.KeyMissing
            ),
            thresholdsState = readyThresholds,
            notifiedState = readyNotified
        )
        assertTrue(blockedIgnored is FinancialDataIntegrity.SpendingAlertInputsResolution.Blocked)
    }

    @Test
    fun pendingKeyCleanup_blocksSmsProcessingFinancialTotalsAndAlerts() {
        val senders = PreferenceReadState.Missing(emptyList<String>())
        val patterns = PreferenceReadState.Missing(DefaultSmsPatterns.allDefaults)
        val ignored = PreferenceReadState.Missing(emptySet<Long>())
        val thresholds = PreferenceReadState.Missing(emptyList<Long>())
        val notified = PreferenceReadState.Missing(NotifiedAlertState())

        assertTrue(
            FinancialDataIntegrity.resolveSmsSources(senders, patterns, pendingKeyCleanup = true)
                is FinancialDataIntegrity.SmsSourceResolution.Blocked
        )
        assertEquals(
            FinancialDataIntegrity.IgnoredIdsResolution.Unavailable(CryptoError.RecoveryPending),
            FinancialDataIntegrity.resolveIgnoredIds(ignored, pendingKeyCleanup = true)
        )
        assertFalse(
            FinancialDataIntegrity.canComputeFinancialTotals(senders, patterns, ignored, pendingKeyCleanup = true)
        )
        assertTrue(
            FinancialDataIntegrity.resolveSpendingAlertInputs(
                sendersState = senders,
                patternsState = patterns,
                ignoredIdsState = ignored,
                thresholdsState = thresholds,
                notifiedState = notified,
                pendingKeyCleanup = true
            ) is FinancialDataIntegrity.SpendingAlertInputsResolution.Blocked
        )
    }

    @Test
    fun dashboardEmptyStateClassifier_distinguishesStorageUnavailablePermissionMissingAndGenuineEmptyStates() {
        val currentMonthFilter = TransactionFilter.currentMonthDefault()
        val allMonthsFilter = TransactionFilter()

        // Storage unavailable takes precedence and never masquerades as "no senders" or "no transactions"
        assertEquals(
            FinancialDataIntegrity.DashboardEmptyPresentation.STORAGE_UNAVAILABLE,
            FinancialDataIntegrity.classifyDashboardEmptyState(
                hasSmsPermission = true,
                smsProcessingBlocked = true,
                hasConfiguredSenders = false,
                filter = currentMonthFilter
            )
        )

        // Missing SMS permission is distinct from empty senders/transactions
        assertEquals(
            FinancialDataIntegrity.DashboardEmptyPresentation.SMS_PERMISSION_MISSING,
            FinancialDataIntegrity.classifyDashboardEmptyState(
                hasSmsPermission = false,
                smsProcessingBlocked = false,
                hasConfiguredSenders = false,
                filter = currentMonthFilter
            )
        )

        // Legitimately empty senders
        assertEquals(
            FinancialDataIntegrity.DashboardEmptyPresentation.NO_SENDERS_CONFIGURED,
            FinancialDataIntegrity.classifyDashboardEmptyState(
                hasSmsPermission = true,
                smsProcessingBlocked = false,
                hasConfiguredSenders = false,
                filter = currentMonthFilter
            )
        )

        // Senders configured, empty current month
        assertEquals(
            FinancialDataIntegrity.DashboardEmptyPresentation.NO_TRANSACTIONS_THIS_MONTH,
            FinancialDataIntegrity.classifyDashboardEmptyState(
                hasSmsPermission = true,
                smsProcessingBlocked = false,
                hasConfiguredSenders = true,
                filter = currentMonthFilter
            )
        )

        // Senders configured, empty filtered/all-months result
        assertEquals(
            FinancialDataIntegrity.DashboardEmptyPresentation.NO_MATCHING_TRANSACTIONS,
            FinancialDataIntegrity.classifyDashboardEmptyState(
                hasSmsPermission = true,
                smsProcessingBlocked = false,
                hasConfiguredSenders = true,
                filter = allMonthsFilter
            )
        )
    }

    @Test
    fun failedSensitiveWrites_returnExplicitFailureAndPreservePriorValues() = runTest {
        val ds = createDataStore("write_failure_no_false_success")
        val cipher = TestCipher()
        val repo = PreferencesRepository(ds, cipher, Mutex())

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repo.saveIgnoredTransactionIds(setOf(5L)))
        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(3_000_000L)))

        cipher.failEncrypt = CryptoError.GeneralFailure

        val senderFail = repo.saveBankSenders(listOf("BluBank", "Saman"))
        val patternFail = repo.saveSmsPatterns(DefaultSmsPatterns.allDefaults)
        val ignoredFail = repo.saveIgnoredTransactionIds(setOf(5L, 6L))
        val thresholdFail = repo.saveSpendingAlertThresholds(listOf(3_000_000L, 6_000_000L))
        val notifiedFail = repo.saveNotifiedAlertState("1404-08", setOf(3_000_000L))

        assertTrue(senderFail is PreferenceWriteResult.Failure)
        assertTrue(patternFail is PreferenceWriteResult.Failure)
        assertTrue(ignoredFail is PreferenceWriteResult.Failure)
        assertTrue(thresholdFail is PreferenceWriteResult.Failure)
        assertTrue(notifiedFail is PreferenceWriteResult.Failure)

        // Re-enable cipher and verify all prior values are untouched
        cipher.failEncrypt = null
        assertEquals(
            PreferenceReadState.Loaded(listOf("BluBank"), wasLegacyPlaintext = false),
            repo.bankSendersState.first()
        )
        assertEquals(
            PreferenceReadState.Loaded(setOf(5L), wasLegacyPlaintext = false),
            repo.ignoredTransactionIdsState.first()
        )
        assertEquals(
            PreferenceReadState.Loaded(listOf(3_000_000L), wasLegacyPlaintext = false),
            repo.spendingAlertThresholdsState.first()
        )
    }

    @Test
    fun backgroundAlertSnapshot_blocksIfAnyRequiredPreferenceIsUnavailable() = runTest {
        val ds = createDataStore("bg_snapshot_all_keys")
        val cipher = TestCipher()
        val repo = PreferencesRepository(ds, cipher, Mutex())

        repo.setSpendingAlertsEnabled(true)
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repo.saveSmsPatterns(DefaultSmsPatterns.allDefaults))
        assertEquals(PreferenceWriteResult.Success, repo.saveIgnoredTransactionIds(setOf(10L)))
        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(5_000_000L)))
        assertEquals(PreferenceWriteResult.Success, repo.saveNotifiedAlertState("1404-08", setOf(5_000_000L)))

        // Healthy store -> Ready
        val readyResult = repo.getBackgroundAlertSnapshot()
        assertTrue(readyResult is BackgroundAlertSnapshotResult.Ready)
        val snapshot = (readyResult as BackgroundAlertSnapshotResult.Ready).snapshot
        assertEquals(listOf("BluBank"), snapshot.bankSenders)
        assertEquals(setOf(10L), snapshot.ignoredTransactionIds)
        assertEquals(listOf(5_000_000L), snapshot.thresholds)
        assertEquals(NotifiedAlertState("1404-08", setOf(5_000_000L)), snapshot.notifiedState)

        // Corrupt ONLY NOTIFIED_MONTH_KEY while the other 4 remain valid -> MUST block snapshot
        val dsCorruptNotified = createDataStore("bg_snapshot_corrupt_notified")
        val repoNotified = PreferencesRepository(dsCorruptNotified, cipher, Mutex())
        assertEquals(PreferenceWriteResult.Success, repoNotified.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repoNotified.saveSpendingAlertThresholds(listOf(5_000_000L)))
        dsCorruptNotified.updateData { prefs ->
            prefs.toMutablePreferences().apply {
                this[PreferencesRepository.Keys.NOTIFIED_MONTH_KEY] = "enc:v1:!!!corrupted!!!"
            }
        }
        val notifiedBlocked = repoNotified.getBackgroundAlertSnapshot()
        assertTrue(notifiedBlocked is BackgroundAlertSnapshotResult.Unavailable)
        assertEquals(
            CryptoError.MalformedCiphertext,
            (notifiedBlocked as BackgroundAlertSnapshotResult.Unavailable)
                .unavailableKeys[SensitivePreferenceKey.NOTIFIED_ALERT_STATE]
        )

        // Corrupt ONLY SMS_PATTERNS while senders/thresholds remain valid -> MUST block snapshot
        val dsCorruptPatterns = createDataStore("bg_snapshot_corrupt_patterns")
        val repoPatterns = PreferencesRepository(dsCorruptPatterns, cipher, Mutex())
        assertEquals(PreferenceWriteResult.Success, repoPatterns.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repoPatterns.saveSpendingAlertThresholds(listOf(5_000_000L)))
        dsCorruptPatterns.updateData { prefs ->
            prefs.toMutablePreferences().apply {
                this[PreferencesRepository.Keys.SMS_PATTERNS] = "enc:v1:!!!corrupted!!!"
            }
        }
        val patternsBlocked = repoPatterns.getBackgroundAlertSnapshot()
        assertTrue(patternsBlocked is BackgroundAlertSnapshotResult.Unavailable)
        assertEquals(
            CryptoError.MalformedCiphertext,
            (patternsBlocked as BackgroundAlertSnapshotResult.Unavailable)
                .unavailableKeys[SensitivePreferenceKey.SMS_PATTERNS]
        )

        // Corrupt ONLY IGNORED_TX_IDS -> MUST block snapshot
        val dsCorruptIgnored = createDataStore("bg_snapshot_corrupt_ignored")
        val repoIgnored = PreferencesRepository(dsCorruptIgnored, cipher, Mutex())
        assertEquals(PreferenceWriteResult.Success, repoIgnored.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repoIgnored.saveSpendingAlertThresholds(listOf(5_000_000L)))
        dsCorruptIgnored.updateData { prefs ->
            prefs.toMutablePreferences().apply {
                this[PreferencesRepository.Keys.IGNORED_TX_IDS] = "enc:v1:!!!corrupted!!!"
            }
        }
        val ignoredBlocked = repoIgnored.getBackgroundAlertSnapshot()
        assertTrue(ignoredBlocked is BackgroundAlertSnapshotResult.Unavailable)
        assertEquals(
            CryptoError.MalformedCiphertext,
            (ignoredBlocked as BackgroundAlertSnapshotResult.Unavailable)
                .unavailableKeys[SensitivePreferenceKey.IGNORED_TRANSACTION_IDS]
        )
    }
}
