package com.bankmanaging.app.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.bankmanaging.app.model.BankTransaction
import com.bankmanaging.app.model.DefaultSmsPatterns
import com.bankmanaging.app.model.PersianDate
import com.bankmanaging.app.model.TransactionKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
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
import java.io.IOException
import java.security.SecureRandom
import java.util.Calendar
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Deterministic concurrency and TOCTOU regression tests verifying that background
 * spending-alert processing coordinates safely with sensitive-storage recovery,
 * concurrent settings mutations, failed persistence, and concurrent SMS broadcasts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundAlertConcurrencyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fixedToday = PersianDate(1404, 8, 15)
    private val fixedMonthRange = PersianDate(1404, 8, 1) to PersianDate(1404, 8, 30)
    private val fixedTodayMillis: Long = run {
        val (gy, gm, gd) = PersianDate.toGregorian(fixedToday.year, fixedToday.month, fixedToday.day)
        Calendar.getInstance().apply {
            set(Calendar.YEAR, gy)
            set(Calendar.MONTH, gm - 1)
            set(Calendar.DAY_OF_MONTH, gd)
            set(Calendar.HOUR_OF_DAY, 12)
            set(Calendar.MINUTE, 30)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private class ControllableDataStore(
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
            val callIdx = updateCalls
            beforeUpdateHook?.invoke(callIdx)
            if (failNextUpdateWithIoException) {
                failNextUpdateWithIoException = false
                events.add("ds_update_failed")
                throw IOException("Simulated DataStore write failure")
            }
            val updated = delegate.updateData(transform)
            events.add("ds_update_ok")
            return updated
        }
    }

    private class ControllableCipher(
        private val events: MutableList<String> = mutableListOf()
    ) : SensitiveDataCipher {
        var currentKey: SecretKey? = generateKey()
        var failEncryptWith: CryptoError? = null
        var failResetKeyWith: CryptoError? = null
        var resetKeyCalls: Int = 0

        override fun isEncryptedValue(value: String?): Boolean = AesGcmEnvelope.isEncryptedValue(value)
        override fun hasSupportedEnvelope(value: String?): Boolean = AesGcmEnvelope.hasSupportedEnvelope(value)

        override fun encrypt(plaintext: String, allowCreateKey: Boolean): EncryptResult {
            failEncryptWith?.let { return EncryptResult.Failure(it) }
            val key = currentKey ?: if (allowCreateKey) {
                generateKey().also { currentKey = it }
            } else {
                return EncryptResult.Failure(CryptoError.KeyMissing)
            }
            return AesGcmEnvelope.encryptWithKey(plaintext, key)
        }

        override fun decrypt(encoded: String): DecryptResult {
            return AesGcmEnvelope.decryptWithKeyProvider(encoded) {
                currentKey?.let { KeyLookupResult.Found(it) }
                    ?: KeyLookupResult.Failure(CryptoError.KeyMissing)
            }
        }

        override fun checkKeystoreAccessibleForCleanup(): KeyResetResult {
            events.add("keystore_preflight")
            return KeyResetResult.Success
        }

        override fun resetKey(): KeyResetResult {
            resetKeyCalls++
            val err = failResetKeyWith
            return if (err != null) {
                events.add("keystore_reset_failed")
                KeyResetResult.Failure(err)
            } else {
                currentKey = null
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

    private fun sampleExpenseTx(id: Long, amountToman: Long): BankTransaction {
        return BankTransaction(
            id = id,
            senderAddress = "BluBank",
            bankName = "بلوبانک",
            type = "خرید",
            kind = TransactionKind.OUTCOME,
            amountToman = amountToman,
            balanceToman = 20_000_000L,
            persianDate = fixedToday,
            hour = 12,
            minute = 0,
            timestampMillis = fixedTodayMillis - 60_000L + id,
            rawMessage = "برداشت $amountToman تومان",
            matchedPatternName = "بلوبانک"
        )
    }

    private fun incomingBluSms(body: String = "بلوبانک\nبرداشت پول\n10,000,000 ریال"): List<IncomingSmsMessage> {
        return listOf(
            IncomingSmsMessage(
                senderAddress = "BluBank",
                body = body,
                timestampMillis = fixedTodayMillis
            )
        )
    }

    private fun recordingDispatcher(target: MutableList<Long>): SpendingAlertNotificationDispatcher {
        return SpendingAlertNotificationDispatcher { payload ->
            target.add(payload.thresholdToman)
            NotificationDispatchResult.Submitted
        }
    }

    @Test
    fun recoveryCompletesDuringPreliminarySmsParsing_staleSnapshotCannotIssueNotificationOrOverwriteHistory() = runTest {
        val rawDs = createRawDataStore("toctou_recovery_completes")
        val cipher = ControllableCipher()
        val sharedMutex = Mutex()
        val foregroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)
        val backgroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)

        assertEquals(SettingWriteResult.Success, foregroundRepo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val enteredParsing = CompletableDeferred<Unit>()
        val resumeParsing = CompletableDeferred<Unit>()
        val postedThresholds = mutableListOf<Long>()

        val alertJob = async {
            BackgroundAlertProcessor.processIncomingMessages(
                incomingMessages = incomingBluSms(),
                prefsRepository = backgroundRepo,
                readInboxTransactions = { _, _ ->
                    enteredParsing.complete(Unit)
                    resumeParsing.await()
                    listOf(sampleExpenseTx(1L, 6_000_000L))
                },
                canPostNotifications = { true },
                dispatcher = recordingDispatcher(postedThresholds),
                todayProvider = { fixedToday },
                monthRangeProvider = { fixedMonthRange }
            )
        }

        enteredParsing.await()

        assertEquals(RecoveryResult.Success, foregroundRepo.resetUnrecoverableSensitivePreferences(userConfirmed = true))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveBankSenders(listOf("Mellat")))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveSpendingAlertThresholds(listOf(1_000_000L)))

        resumeParsing.complete(Unit)
        val result = alertJob.await()

        assertTrue(result is AlertCommitResult.AbortedStaleConfiguration)
        assertTrue(postedThresholds.isEmpty())
        assertEquals(
            PreferenceReadState.Missing(NotifiedAlertState()),
            foregroundRepo.getNotifiedAlertState()
        )
    }

    @Test
    fun recoveryFailsPartialCleanupDuringParsing_abortsWithPendingKeyCleanupAndZeroNotifications() = runTest {
        val rawDs = createRawDataStore("toctou_recovery_partial")
        val cipher = ControllableCipher()
        val sharedMutex = Mutex()
        val foregroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)
        val backgroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)

        assertEquals(SettingWriteResult.Success, foregroundRepo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val enteredParsing = CompletableDeferred<Unit>()
        val resumeParsing = CompletableDeferred<Unit>()
        val postedThresholds = mutableListOf<Long>()

        val alertJob = async {
            BackgroundAlertProcessor.processIncomingMessages(
                incomingMessages = incomingBluSms(),
                prefsRepository = backgroundRepo,
                readInboxTransactions = { _, _ ->
                    enteredParsing.complete(Unit)
                    resumeParsing.await()
                    listOf(sampleExpenseTx(1L, 7_000_000L))
                },
                canPostNotifications = { true },
                dispatcher = recordingDispatcher(postedThresholds),
                todayProvider = { fixedToday },
                monthRangeProvider = { fixedMonthRange }
            )
        }

        enteredParsing.await()
        cipher.failResetKeyWith = CryptoError.GeneralFailure
        assertEquals(
            RecoveryResult.PartialKeyCleanupFailed(CryptoError.GeneralFailure),
            foregroundRepo.resetUnrecoverableSensitivePreferences(userConfirmed = true)
        )

        resumeParsing.complete(Unit)
        val result = alertJob.await()

        assertEquals(AlertCommitResult.AbortedPendingKeyCleanup, result)
        assertTrue(postedThresholds.isEmpty())
    }

    @Test
    fun ignoredTransactionMutationDuringParsing_invalidatesStaleSnapshotAndBlocksAlert() = runTest {
        val rawDs = createRawDataStore("toctou_ignored_changed")
        val cipher = ControllableCipher()
        val sharedMutex = Mutex()
        val foregroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)
        val backgroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)

        assertEquals(SettingWriteResult.Success, foregroundRepo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val enteredParsing = CompletableDeferred<Unit>()
        val resumeParsing = CompletableDeferred<Unit>()
        val postedThresholds = mutableListOf<Long>()

        val alertJob = async {
            BackgroundAlertProcessor.processIncomingMessages(
                incomingMessages = incomingBluSms(),
                prefsRepository = backgroundRepo,
                readInboxTransactions = { _, _ ->
                    enteredParsing.complete(Unit)
                    resumeParsing.await()
                    listOf(sampleExpenseTx(101L, 8_000_000L))
                },
                canPostNotifications = { true },
                dispatcher = recordingDispatcher(postedThresholds),
                todayProvider = { fixedToday },
                monthRangeProvider = { fixedMonthRange }
            )
        }

        enteredParsing.await()
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveIgnoredTransactionIds(setOf(101L)))

        resumeParsing.complete(Unit)
        val result = alertJob.await()

        assertTrue(result is AlertCommitResult.AbortedStaleConfiguration)
        assertTrue(postedThresholds.isEmpty())
        assertEquals(
            PreferenceReadState.Missing(NotifiedAlertState()),
            foregroundRepo.getNotifiedAlertState()
        )
    }

    @Test
    fun unavailablePreferencesAcrossAnyOfFiveDomains_preventAlertProcessing() = runTest {
        val keysToCorrupt = listOf(
            PreferencesRepository.Keys.BANK_SENDERS to SensitivePreferenceKey.BANK_SENDERS,
            PreferencesRepository.Keys.SMS_PATTERNS to SensitivePreferenceKey.SMS_PATTERNS,
            PreferencesRepository.Keys.IGNORED_TX_IDS to SensitivePreferenceKey.IGNORED_TRANSACTION_IDS,
            PreferencesRepository.Keys.SPENDING_ALERT_THRESHOLDS to SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS,
            PreferencesRepository.Keys.NOTIFIED_MONTH_KEY to SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
            PreferencesRepository.Keys.ALERT_NOTIFICATION_OUTBOX to SensitivePreferenceKey.NOTIFIED_ALERT_STATE
        )

        for ((prefKey, logicalKey) in keysToCorrupt) {
            val rawDs = createRawDataStore("unavail_${prefKey.name}")
            val cipher = ControllableCipher()
            val repo = PreferencesRepository(rawDs, cipher, Mutex())

            assertEquals(SettingWriteResult.Success, repo.setSpendingAlertsEnabled(true))
            assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
            assertEquals(PreferenceWriteResult.Success, repo.saveSmsPatterns(DefaultSmsPatterns.allDefaults))
            assertEquals(PreferenceWriteResult.Success, repo.saveIgnoredTransactionIds(setOf(99L)))
            assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(5_000_000L)))
            assertEquals(PreferenceWriteResult.Success, repo.saveNotifiedAlertState("1404-08", emptySet()))

            rawDs.updateData { prefs ->
                prefs.toMutablePreferences().apply {
                    this[prefKey] = "enc:v1:!!!corrupted!!!"
                }
            }

            val posted = mutableListOf<Long>()
            val result = BackgroundAlertProcessor.processIncomingMessages(
                incomingMessages = incomingBluSms(),
                prefsRepository = repo,
                readInboxTransactions = { _, _ -> listOf(sampleExpenseTx(1L, 9_000_000L)) },
                canPostNotifications = { true },
                dispatcher = recordingDispatcher(posted),
                todayProvider = { fixedToday },
                monthRangeProvider = { fixedMonthRange }
            )

            assertTrue("Expected AbortedUnavailable for ${prefKey.name}, got $result", result is AlertCommitResult.AbortedUnavailable)
            assertEquals(
                CryptoError.MalformedCiphertext,
                (result as AlertCommitResult.AbortedUnavailable).unavailableKeys[logicalKey]
            )
            assertTrue(posted.isEmpty())
        }
    }

    @Test
    fun successfulAlert_usesCurrentSettingsAndCurrentIgnoredTransactionIds() = runTest {
        val rawDs = createRawDataStore("alert_success_ignored_respected")
        val cipher = ControllableCipher()
        val repo = PreferencesRepository(rawDs, cipher, Mutex())

        assertEquals(SettingWriteResult.Success, repo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repo.saveIgnoredTransactionIds(setOf(2L)))
        assertEquals(
            PreferenceWriteResult.Success,
            repo.saveSpendingAlertThresholds(listOf(5_000_000L, 12_000_000L))
        )

        val posted = mutableListOf<Long>()
        val result = BackgroundAlertProcessor.processIncomingMessages(
            incomingMessages = incomingBluSms(body = "بلوبانک\nبرداشت پول\n10,000,000 ریال"),
            prefsRepository = repo,
            readInboxTransactions = { _, _ ->
                // Tx #1 = 6M (active), Tx #2 = 10M (IGNORED!), incoming = 1M (active) -> total = 7M
                listOf(
                    sampleExpenseTx(1L, 6_000_000L),
                    sampleExpenseTx(2L, 10_000_000L)
                )
            },
            canPostNotifications = { true },
            dispatcher = recordingDispatcher(posted),
            todayProvider = { fixedToday },
            monthRangeProvider = { fixedMonthRange }
        )

        assertTrue(result is AlertCommitResult.Committed)
        val committed = result as AlertCommitResult.Committed
        assertEquals(listOf(5_000_000L), committed.submittedThresholds)
        assertEquals(listOf(5_000_000L), posted)
        assertEquals(
            PreferenceReadState.Loaded(
                NotifiedAlertState("1404-08", setOf(5_000_000L)),
                wasLegacyPlaintext = false
            ),
            repo.getNotifiedAlertState()
        )
    }

    @Test
    fun concurrentBroadcasts_preserveNotificationHistoryAndNeverDuplicateSameThreshold() = runTest {
        val rawDs = createRawDataStore("concurrent_broadcasts_dedup")
        val cipher = ControllableCipher()
        val sharedMutex = Mutex()
        val repoA = PreferencesRepository(rawDs, cipher, sharedMutex)
        val repoB = PreferencesRepository(rawDs, cipher, sharedMutex)

        assertEquals(SettingWriteResult.Success, repoA.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, repoA.saveBankSenders(listOf("BluBank")))
        assertEquals(
            PreferenceWriteResult.Success,
            repoA.saveSpendingAlertThresholds(listOf(5_000_000L, 10_000_000L))
        )

        val bothParsed = CompletableDeferred<Unit>()
        val parsedA = CompletableDeferred<Unit>()
        val parsedB = CompletableDeferred<Unit>()
        val postedNotifications = mutableListOf<Long>()

        val jobA = async {
            BackgroundAlertProcessor.processIncomingMessages(
                incomingMessages = incomingBluSms(body = "بلوبانک\nبرداشت پول\n10,000,000 ریال"),
                prefsRepository = repoA,
                readInboxTransactions = { _, _ ->
                    parsedA.complete(Unit)
                    bothParsed.await()
                    listOf(sampleExpenseTx(1L, 6_000_000L)) // 7M -> crosses 5M only
                },
                canPostNotifications = { true },
                dispatcher = recordingDispatcher(postedNotifications),
                todayProvider = { fixedToday },
                monthRangeProvider = { fixedMonthRange }
            )
        }

        val jobB = async {
            BackgroundAlertProcessor.processIncomingMessages(
                incomingMessages = incomingBluSms(body = "بلوبانک\nبرداشت پول\n20,000,000 ریال"),
                prefsRepository = repoB,
                readInboxTransactions = { _, _ ->
                    parsedB.complete(Unit)
                    bothParsed.await()
                    listOf(sampleExpenseTx(1L, 6_000_000L)) // 8M -> also crosses 5M only
                },
                canPostNotifications = { true },
                dispatcher = recordingDispatcher(postedNotifications),
                todayProvider = { fixedToday },
                monthRangeProvider = { fixedMonthRange }
            )
        }

        parsedA.await()
        parsedB.await()
        bothParsed.complete(Unit)

        val resA = jobA.await()
        val resB = jobB.await()

        val results = listOf(resA, resB)
        assertEquals(1, results.count { it is AlertCommitResult.Committed })
        assertEquals(1, results.count { it is AlertCommitResult.NoOp })
        assertEquals(listOf(5_000_000L), postedNotifications)

        // Subsequent broadcast crosses 10M -> preserves 5M in history and dispatches ONLY 10M
        val resC = BackgroundAlertProcessor.processIncomingMessages(
            incomingMessages = incomingBluSms(body = "بلوبانک\nبرداشت پول\n50,000,000 ریال"),
            prefsRepository = repoB,
            readInboxTransactions = { _, _ -> listOf(sampleExpenseTx(1L, 7_000_000L)) }, // 12M
            canPostNotifications = { true },
            dispatcher = recordingDispatcher(postedNotifications),
            todayProvider = { fixedToday },
            monthRangeProvider = { fixedMonthRange }
        )
        assertTrue(resC is AlertCommitResult.Committed)
        assertEquals(listOf(5_000_000L, 10_000_000L), postedNotifications)
        assertEquals(
            PreferenceReadState.Loaded(
                NotifiedAlertState("1404-08", setOf(5_000_000L, 10_000_000L)),
                wasLegacyPlaintext = false
            ),
            repoA.getNotifiedAlertState()
        )
    }

    @Test
    fun recoveryCannotInterleaveBetweenAlertValidationPendingPersistDispatchAndFinalization() = runTest {
        val events = mutableListOf<String>()
        val rawDs = createRawDataStore("alert_recovery_no_interleave")
        val ds = ControllableDataStore(rawDs, events)
        val cipher = ControllableCipher(events)
        val sharedMutex = Mutex()
        val foregroundRepo = PreferencesRepository(ds, cipher, sharedMutex)
        val backgroundRepo = PreferencesRepository(ds, cipher, sharedMutex)

        assertEquals(SettingWriteResult.Success, foregroundRepo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val snap = (backgroundRepo.getBackgroundAlertSnapshot() as BackgroundAlertSnapshotResult.Ready).snapshot
        events.clear()

        val enteredPhase1Persist = CompletableDeferred<Unit>()
        val allowPhase1ToFinish = CompletableDeferred<Unit>()
        val phase1CallIdx = ds.updateCalls + 1

        ds.beforeUpdateHook = { callIdx ->
            if (callIdx == phase1CallIdx) {
                enteredPhase1Persist.complete(Unit)
                allowPhase1ToFinish.await()
            }
        }

        val alertCommitJob = async {
            backgroundRepo.evaluateAndCommitSpendingAlerts(
                expectedConfigRevision = snap.configRevision,
                currentMonthOutcome = 7_000_000L,
                currentMonthKey = "1404-08",
                monthLabelProvider = { "آبان ۱۴۰۴" },
                canPostNotifications = { true },
                dispatcher = SpendingAlertNotificationDispatcher { payload ->
                    events.add("notify_${payload.thresholdToman}")
                    NotificationDispatchResult.Submitted
                }
            )
        }

        enteredPhase1Persist.await()

        val recoveryJob = async {
            foregroundRepo.resetUnrecoverableSensitivePreferences(userConfirmed = true)
        }
        assertFalse(recoveryJob.isCompleted)
        assertEquals(0, cipher.resetKeyCalls)

        // Release Phase 1 -> Phase 1 persist, dispatch, AND Phase 3 finalization MUST all finish before recovery starts
        allowPhase1ToFinish.complete(Unit)
        assertTrue(alertCommitJob.await() is AlertCommitResult.Committed)
        assertEquals(RecoveryResult.Success, recoveryJob.await())

        assertEquals(
            listOf(
                "ds_update_ok",        // Phase 1: pending outbox persisted
                "notify_5000000",      // Phase 2: notification submitted
                "ds_update_ok",        // Phase 3: history finalized & outbox cleared
                "keystore_preflight",  // Recovery starts only after mutex released
                "ds_update_ok",        // Recovery clears DataStore + sets pending flag
                "keystore_reset_ok",   // Recovery deletes Keystore key
                "ds_update_ok"         // Recovery clears pending flag
            ),
            events
        )
    }

    @Test
    fun failedNotificationHistoryWrite_returnsPersistenceFailedAndPostsNoNotification() = runTest {
        val rawDs = createRawDataStore("alert_persist_fail")
        val ds = ControllableDataStore(rawDs)
        val cipher = ControllableCipher()
        val repo = PreferencesRepository(ds, cipher, Mutex())

        assertEquals(SettingWriteResult.Success, repo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val snap = (repo.getBackgroundAlertSnapshot() as BackgroundAlertSnapshotResult.Ready).snapshot

        // Case 1: DataStore IOException during Phase 1 pending-outbox write
        ds.failNextUpdateWithIoException = true
        val posted = mutableListOf<Long>()
        val ioFailResult = repo.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = snap.configRevision,
            currentMonthOutcome = 8_000_000L,
            currentMonthKey = "1404-08",
            monthLabelProvider = { "آبان ۱۴۰۴" },
            canPostNotifications = { true },
            dispatcher = recordingDispatcher(posted)
        )
        assertTrue(ioFailResult is AlertCommitResult.PersistenceFailed)
        assertTrue((ioFailResult as AlertCommitResult.PersistenceFailed).failure.isStorageError)
        assertTrue(ioFailResult.submittedBeforeFailure.isEmpty())
        assertTrue(posted.isEmpty())

        // Case 2: Encryption failure during Phase 1 pending-outbox write
        cipher.failEncryptWith = CryptoError.GeneralFailure
        val encFailResult = repo.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = snap.configRevision,
            currentMonthOutcome = 8_000_000L,
            currentMonthKey = "1404-08",
            monthLabelProvider = { "آبان ۱۴۰۴" },
            canPostNotifications = { true },
            dispatcher = recordingDispatcher(posted)
        )
        assertTrue(encFailResult is AlertCommitResult.PersistenceFailed)
        assertEquals(
            CryptoError.GeneralFailure,
            (encFailResult as AlertCommitResult.PersistenceFailed).failure.error
        )
        assertTrue(posted.isEmpty())
        assertEquals(PreferenceReadState.Missing(NotifiedAlertState()), repo.getNotifiedAlertState())
    }

    @Test
    fun disablingAlertsDuringPreliminaryParsing_invalidatesRevisionAndAbortsWithoutNotification() = runTest {
        val rawDs = createRawDataStore("alert_disabled_mid_flight")
        val cipher = ControllableCipher()
        val sharedMutex = Mutex()
        val foregroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)
        val backgroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)

        assertEquals(SettingWriteResult.Success, foregroundRepo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val enteredParsing = CompletableDeferred<Unit>()
        val resumeParsing = CompletableDeferred<Unit>()
        val posted = mutableListOf<Long>()

        val alertJob = async {
            BackgroundAlertProcessor.processIncomingMessages(
                incomingMessages = incomingBluSms(),
                prefsRepository = backgroundRepo,
                readInboxTransactions = { _, _ ->
                    enteredParsing.complete(Unit)
                    resumeParsing.await()
                    listOf(sampleExpenseTx(1L, 8_000_000L))
                },
                canPostNotifications = { true },
                dispatcher = recordingDispatcher(posted),
                todayProvider = { fixedToday },
                monthRangeProvider = { fixedMonthRange }
            )
        }

        enteredParsing.await()
        assertEquals(SettingWriteResult.Success, foregroundRepo.setSpendingAlertsEnabled(false))
        resumeParsing.complete(Unit)

        val result = alertJob.await()
        assertTrue("Expected AbortedStaleConfiguration, got $result", result is AlertCommitResult.AbortedStaleConfiguration)
        assertTrue(posted.isEmpty())
    }
}
