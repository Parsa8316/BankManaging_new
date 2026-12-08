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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
 * Deterministic tests covering:
 * - Part 1: Alert-setting mutex serialization, atomic configRevision bumps, failed writes,
 *   stale-snapshot rejection, and concurrent setting/recovery/commit ordering.
 * - Part 2: Encrypted two-phase notification outbox, synchronous dispatch failures, process
 *   interruptions (after pending persistence and after dispatch before finalization),
 *   deterministic notification IDs without duplicate visible cards, multiple thresholds,
 *   and missing notification permission.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AlertReliabilityAndSettingConcurrencyTest {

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
            set(Calendar.HOUR_OF_DAY, 14)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    /**
     * Simulates Android's NotificationManager tray semantics where calling notify(id, ...) with
     * the same notification ID updates/replaces the existing visible notification card in place.
     */
    private class FakeNotificationTray(
        private val behavior: (SpendingAlertNotificationPayload) -> NotificationDispatchResult = {
            NotificationDispatchResult.Submitted
        }
    ) : SpendingAlertNotificationDispatcher {
        val visibleNotificationsById = linkedMapOf<Int, SpendingAlertNotificationPayload>()
        val dispatchHistory = mutableListOf<SpendingAlertNotificationPayload>()

        override fun dispatch(payload: SpendingAlertNotificationPayload): NotificationDispatchResult {
            dispatchHistory.add(payload)
            val result = behavior(payload)
            if (result is NotificationDispatchResult.Submitted) {
                visibleNotificationsById[payload.notificationId] = payload
            }
            return result
        }
    }

    private class ControllableDataStore(
        private val delegate: DataStore<Preferences>,
        private val events: MutableList<String> = mutableListOf()
    ) : DataStore<Preferences> {
        var failUpdateOnCall: Int? = null
        var failNextUpdateWithIoException: Boolean = false
        var updateCalls: Int = 0
        var beforeUpdateHook: (suspend (Int) -> Unit)? = null

        override val data: Flow<Preferences>
            get() = delegate.data

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            updateCalls++
            val callIdx = updateCalls
            beforeUpdateHook?.invoke(callIdx)
            if (failNextUpdateWithIoException || failUpdateOnCall == callIdx) {
                failNextUpdateWithIoException = false
                if (failUpdateOnCall == callIdx) failUpdateOnCall = null
                events.add("ds_update_failed_$callIdx")
                throw IOException("Simulated DataStore write failure on call #$callIdx")
            }
            val updated = delegate.updateData(transform)
            events.add("ds_update_ok_$callIdx")
            return updated
        }
    }

    private class TestAesGcmCipher(
        private val events: MutableList<String> = mutableListOf(),
        initialKey: SecretKey = generateKey()
    ) : SensitiveDataCipher {
        var currentKey: SecretKey? = initialKey

        override fun isEncryptedValue(value: String?): Boolean = AesGcmEnvelope.isEncryptedValue(value)
        override fun hasSupportedEnvelope(value: String?): Boolean = AesGcmEnvelope.hasSupportedEnvelope(value)

        override fun encrypt(plaintext: String, allowCreateKey: Boolean): EncryptResult {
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
            currentKey = null
            events.add("keystore_reset_ok")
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
            balanceToman = 15_000_000L,
            persianDate = fixedToday,
            hour = 13,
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

    // ==================== PART 1 — Alert Setting Concurrency Tests ====================

    @Test
    fun configRevisionIncrementsOnEveryAlertRelevantSettingChange() = runTest {
        val rawDs = createRawDataStore("rev_increments_all")
        val repo = PreferencesRepository(rawDs, TestAesGcmCipher(), Mutex())

        var prevRev = repo.sensitivePreferencesSnapshot.first().configRevision
        assertEquals(0L, prevRev)

        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        var nextRev = repo.sensitivePreferencesSnapshot.first().configRevision
        assertTrue(nextRev > prevRev)
        prevRev = nextRev

        assertEquals(PreferenceWriteResult.Success, repo.saveSmsPatterns(DefaultSmsPatterns.allDefaults))
        nextRev = repo.sensitivePreferencesSnapshot.first().configRevision
        assertTrue(nextRev > prevRev)
        prevRev = nextRev

        assertEquals(PreferenceWriteResult.Success, repo.saveIgnoredTransactionIds(setOf(42L)))
        nextRev = repo.sensitivePreferencesSnapshot.first().configRevision
        assertTrue(nextRev > prevRev)
        prevRev = nextRev

        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(5_000_000L)))
        nextRev = repo.sensitivePreferencesSnapshot.first().configRevision
        assertTrue(nextRev > prevRev)
        prevRev = nextRev

        assertEquals(SettingWriteResult.Success, repo.setSpendingAlertsEnabled(true))
        nextRev = repo.sensitivePreferencesSnapshot.first().configRevision
        assertTrue(nextRev > prevRev)
        assertTrue(repo.sensitivePreferencesSnapshot.first().spendingAlertsEnabled)
        prevRev = nextRev

        assertEquals(SettingWriteResult.Success, repo.setUsePersianDigits(false))
        nextRev = repo.sensitivePreferencesSnapshot.first().configRevision
        assertTrue(nextRev > prevRev)
    }

    @Test
    fun failedDataStoreWriteOnSetSpendingAlertsEnabled_returnsFailureAndPreservesPreviousState() = runTest {
        val rawDs = createRawDataStore("alert_toggle_write_fail")
        val ds = ControllableDataStore(rawDs)
        val repo = PreferencesRepository(ds, TestAesGcmCipher(), Mutex())

        assertEquals(SettingWriteResult.Success, repo.setSpendingAlertsEnabled(true))
        val revBeforeFailure = repo.sensitivePreferencesSnapshot.first().configRevision
        assertTrue(repo.spendingAlertsEnabled.first())

        // Inject IOException on disable attempt
        ds.failNextUpdateWithIoException = true
        val failResult = repo.setSpendingAlertsEnabled(false)
        assertEquals(SettingWriteResult.Failure(isStorageError = true), failResult)

        // Previous stored value and revision MUST remain untouched (never false success)
        assertTrue(repo.spendingAlertsEnabled.first())
        assertTrue(repo.sensitivePreferencesSnapshot.first().spendingAlertsEnabled)
        assertEquals(revBeforeFailure, repo.sensitivePreferencesSnapshot.first().configRevision)
    }

    @Test
    fun enablingAlertsDuringPreliminaryProcessing_usesLatestConfigurationAndRejectsStaleSnapshot() = runTest {
        val rawDs = createRawDataStore("enabling_during_prelim")
        val cipher = TestAesGcmCipher()
        val sharedMutex = Mutex()
        val foregroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)
        val backgroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)

        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveSpendingAlertThresholds(listOf(5_000_000L)))
        // Alerts start DISABLED
        val staleDisabledSnap = (backgroundRepo.getBackgroundAlertSnapshot() as BackgroundAlertSnapshotResult.Ready).snapshot
        assertFalse(staleDisabledSnap.alertsEnabled)

        // User enables alerts
        assertEquals(SettingWriteResult.Success, foregroundRepo.setSpendingAlertsEnabled(true))

        // A stale snapshot taken before enabling MUST be rejected as AbortedStaleConfiguration
        val tray = FakeNotificationTray()
        val staleAttempt = backgroundRepo.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = staleDisabledSnap.configRevision,
            currentMonthOutcome = 8_000_000L,
            currentMonthKey = "1404-08",
            monthLabelProvider = { "آبان ۱۴۰۴" },
            canPostNotifications = { true },
            dispatcher = tray
        )
        assertTrue(staleAttempt is AlertCommitResult.AbortedStaleConfiguration)
        assertTrue(tray.dispatchHistory.isEmpty())

        // Fresh background processing observes the latest enabled configuration and commits cleanly
        val freshResult = BackgroundAlertProcessor.processIncomingMessages(
            incomingMessages = incomingBluSms(),
            prefsRepository = backgroundRepo,
            readInboxTransactions = { _, _ -> listOf(sampleExpenseTx(1L, 6_000_000L)) },
            canPostNotifications = { true },
            dispatcher = tray,
            todayProvider = { fixedToday },
            monthRangeProvider = { fixedMonthRange }
        )
        assertTrue(freshResult is AlertCommitResult.Committed)
        assertEquals(1, tray.visibleNotificationsById.size)
    }

    @Test
    fun abaAlertToggleDuringPreliminaryParsing_invalidatesStaleSnapshot() = runTest {
        val rawDs = createRawDataStore("aba_toggle_stale")
        val cipher = TestAesGcmCipher()
        val sharedMutex = Mutex()
        val foregroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)
        val backgroundRepo = PreferencesRepository(rawDs, cipher, sharedMutex)

        assertEquals(SettingWriteResult.Success, foregroundRepo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val enteredParsing = CompletableDeferred<Unit>()
        val resumeParsing = CompletableDeferred<Unit>()
        val tray = FakeNotificationTray()

        val job = async {
            BackgroundAlertProcessor.processIncomingMessages(
                incomingMessages = incomingBluSms(),
                prefsRepository = backgroundRepo,
                readInboxTransactions = { _, _ ->
                    enteredParsing.complete(Unit)
                    resumeParsing.await()
                    listOf(sampleExpenseTx(1L, 7_000_000L))
                },
                canPostNotifications = { true },
                dispatcher = tray,
                todayProvider = { fixedToday },
                monthRangeProvider = { fixedMonthRange }
            )
        }

        enteredParsing.await()
        // Toggle OFF then back ON (ABA mutation) while background parsing is in flight
        assertEquals(SettingWriteResult.Success, foregroundRepo.setSpendingAlertsEnabled(false))
        assertEquals(SettingWriteResult.Success, foregroundRepo.setSpendingAlertsEnabled(true))
        resumeParsing.complete(Unit)

        val result = job.await()
        assertTrue(result is AlertCommitResult.AbortedStaleConfiguration)
        assertTrue(tray.dispatchHistory.isEmpty())
    }

    @Test
    fun alertSettingUpdateCannotInterleaveWithFinalAlertCommit() = runTest {
        val events = mutableListOf<String>()
        val rawDs = createRawDataStore("setting_no_interleave_commit")
        val ds = ControllableDataStore(rawDs, events)
        val cipher = TestAesGcmCipher(events)
        val sharedMutex = Mutex()
        val foregroundRepo = PreferencesRepository(ds, cipher, sharedMutex)
        val backgroundRepo = PreferencesRepository(ds, cipher, sharedMutex)

        assertEquals(SettingWriteResult.Success, foregroundRepo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, foregroundRepo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val snap = (backgroundRepo.getBackgroundAlertSnapshot() as BackgroundAlertSnapshotResult.Ready).snapshot
        events.clear()

        val enteredPhase1 = CompletableDeferred<Unit>()
        val allowPhase1Finish = CompletableDeferred<Unit>()
        val phase1CallIdx = ds.updateCalls + 1
        ds.beforeUpdateHook = { callIdx ->
            if (callIdx == phase1CallIdx) {
                enteredPhase1.complete(Unit)
                allowPhase1Finish.await()
            }
        }

        val commitJob = async {
            backgroundRepo.evaluateAndCommitSpendingAlerts(
                expectedConfigRevision = snap.configRevision,
                currentMonthOutcome = 7_000_000L,
                currentMonthKey = "1404-08",
                monthLabelProvider = { "آبان ۱۴۰۴" },
                canPostNotifications = { true },
                dispatcher = SpendingAlertNotificationDispatcher { payload ->
                    events.add("dispatch_${payload.thresholdToman}")
                    NotificationDispatchResult.Submitted
                }
            )
        }

        enteredPhase1.await()

        val toggleJob = async {
            val res = foregroundRepo.setSpendingAlertsEnabled(false)
            events.add("toggle_done")
            res
        }
        assertFalse(toggleJob.isCompleted)

        allowPhase1Finish.complete(Unit)
        assertTrue(commitJob.await() is AlertCommitResult.Committed)
        assertEquals(SettingWriteResult.Success, toggleJob.await())

        // All 3 phases of alert commit MUST complete before setSpendingAlertsEnabled runs
        val dispatchIdx = events.indexOf("dispatch_5000000")
        val toggleDoneIdx = events.indexOf("toggle_done")
        val finalizeIdx = events.indexOf("ds_update_ok_${phase1CallIdx + 1}")
        val toggleWriteIdx = events.indexOf("ds_update_ok_${phase1CallIdx + 2}")
        assertTrue(dispatchIdx in 0 until finalizeIdx)
        assertTrue(finalizeIdx < toggleWriteIdx)
        assertTrue(toggleWriteIdx < toggleDoneIdx)
    }

    @Test
    fun concurrentAlertSettingWriteAndRecoveryAreSerialized() = runTest {
        val events = mutableListOf<String>()
        val rawDs = createRawDataStore("setting_recovery_serialized")
        val ds = ControllableDataStore(rawDs, events)
        val cipher = TestAesGcmCipher(events)
        val sharedMutex = Mutex()
        val repoA = PreferencesRepository(ds, cipher, sharedMutex)
        val repoB = PreferencesRepository(ds, cipher, sharedMutex)

        assertEquals(PreferenceWriteResult.Success, repoA.saveBankSenders(listOf("BluBank")))
        events.clear()

        val enteredRecoveryClear = CompletableDeferred<Unit>()
        val allowRecoveryClear = CompletableDeferred<Unit>()
        val recoveryClearCallIdx = ds.updateCalls + 1
        ds.beforeUpdateHook = { callIdx ->
            if (callIdx == recoveryClearCallIdx) {
                enteredRecoveryClear.complete(Unit)
                allowRecoveryClear.await()
            }
        }

        val recoveryJob = async {
            val res = repoA.resetUnrecoverableSensitivePreferences(userConfirmed = true)
            events.add("recovery_done")
            res
        }

        enteredRecoveryClear.await()

        val toggleJob = async {
            val res = repoB.setSpendingAlertsEnabled(true)
            events.add("toggle_done")
            res
        }
        assertFalse(toggleJob.isCompleted)

        allowRecoveryClear.complete(Unit)
        assertEquals(RecoveryResult.Success, recoveryJob.await())
        assertEquals(SettingWriteResult.Success, toggleJob.await())

        assertTrue(events.indexOf("keystore_reset_ok") < events.indexOf("ds_update_ok_${recoveryClearCallIdx + 2}"))
        assertTrue(events.indexOf("recovery_done") < events.indexOf("toggle_done"))
        assertTrue(repoA.spendingAlertsEnabled.first())
    }

    // ==================== PART 2 — Encrypted Outbox & Notification Reliability Tests ====================

    @Test
    fun synchronousDispatchFailure_keepsNotificationEncryptedAndRetryableWithoutMarkingSubmitted() = runTest {
        val rawDs = createRawDataStore("dispatch_sync_failure")
        val cipher = TestAesGcmCipher()
        val repo = PreferencesRepository(rawDs, cipher, Mutex())

        assertEquals(SettingWriteResult.Success, repo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val snap = (repo.getBackgroundAlertSnapshot() as BackgroundAlertSnapshotResult.Ready).snapshot

        // First attempt throws a synchronous RuntimeException from NotificationManager
        val throwingDispatcher = SpendingAlertNotificationDispatcher {
            throw IllegalStateException("Notification service unavailable")
        }

        val failResult = repo.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = snap.configRevision,
            currentMonthOutcome = 7_500_000L,
            currentMonthKey = "1404-08",
            monthLabelProvider = { "آبان ۱۴۰۴" },
            canPostNotifications = { true },
            dispatcher = throwingDispatcher
        )

        assertTrue("Expected DispatchIncomplete, got $failResult", failResult is AlertCommitResult.DispatchIncomplete)
        val incomplete = failResult as AlertCommitResult.DispatchIncomplete
        assertTrue(incomplete.submittedThresholds.isEmpty())
        assertEquals(1, incomplete.retryableFailures.size)
        val retryEntry = incomplete.retryableFailures.first()
        assertEquals(5_000_000L, retryEntry.thresholdToman)
        assertEquals(AlertDispatchStatus.RETRYABLE_FAILURE, retryEntry.status)
        assertEquals(1, retryEntry.attemptCount)
        assertEquals(
            SpendingAlertNotifier.deterministicNotificationId("1404-08", 5_000_000L),
            retryEntry.notificationId
        )

        // Verify stored outbox in DataStore is encrypted at rest and leaks no plaintext
        val rawOutbox = rawDs.data.first()[PreferencesRepository.Keys.ALERT_NOTIFICATION_OUTBOX]
        assertNotNull(rawOutbox)
        assertTrue(rawOutbox!!.startsWith(KeystoreCrypto.ENCRYPTED_PREFIX))
        assertFalse(rawOutbox.contains("5000000"))
        assertFalse(rawOutbox.contains("1404-08"))

        // Verify threshold is NOT falsely marked as submitted in history
        val stateAfterFail = (repo.getNotifiedAlertState() as PreferenceReadState.Loaded).value
        assertTrue(stateAfterFail.notifiedThresholds.isEmpty())
        assertEquals(1, stateAfterFail.pendingOutbox.size)

        // Next safe pass retries with a working dispatcher using the EXACT same notificationId
        val tray = FakeNotificationTray()
        val retryResult = repo.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = snap.configRevision,
            currentMonthOutcome = 7_500_000L,
            currentMonthKey = "1404-08",
            monthLabelProvider = { "آبان ۱۴۰۴" },
            canPostNotifications = { true },
            dispatcher = tray
        )

        assertTrue(retryResult is AlertCommitResult.Committed)
        val committed = retryResult as AlertCommitResult.Committed
        assertEquals(listOf(5_000_000L), committed.submittedThresholds)
        assertEquals(setOf(5_000_000L), committed.updatedState.notifiedThresholds)
        assertTrue(committed.updatedState.pendingOutbox.isEmpty())
        assertEquals(1, tray.visibleNotificationsById.size)
        assertEquals(retryEntry.notificationId, tray.dispatchHistory.single().notificationId)
    }

    @Test
    fun processInterruptionAfterPendingPersistence_recoversPendingOutboxOnRestart() = runTest {
        val dsFile = File(tempFolder.root, "crash_after_phase1.preferences_pb")
        val rawDs = PreferenceDataStoreFactory.create(scope = backgroundScope, produceFile = { dsFile })
        val cipher = TestAesGcmCipher()
        val repoBeforeCrash = PreferencesRepository(rawDs, cipher, Mutex())

        assertEquals(SettingWriteResult.Success, repoBeforeCrash.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, repoBeforeCrash.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repoBeforeCrash.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val snap = (repoBeforeCrash.getBackgroundAlertSnapshot() as BackgroundAlertSnapshotResult.Ready).snapshot

        // Simulate abrupt process termination right after Phase 1 (before notification is submitted)
        class SimulatedProcessDeath : Error("Simulated process crash after Phase 1")
        val crashingDispatcher = SpendingAlertNotificationDispatcher {
            throw SimulatedProcessDeath()
        }

        var crashed = false
        try {
            repoBeforeCrash.evaluateAndCommitSpendingAlerts(
                expectedConfigRevision = snap.configRevision,
                currentMonthOutcome = 6_500_000L,
                currentMonthKey = "1404-08",
                monthLabelProvider = { "آبان ۱۴۰۴" },
                canPostNotifications = { true },
                dispatcher = crashingDispatcher
            )
        } catch (_: SimulatedProcessDeath) {
            crashed = true
        }
        assertTrue(crashed)

        // New repository instance (simulating app restart) detects PENDING entry on disk
        val repoAfterRestart = PreferencesRepository(rawDs, cipher, Mutex())
        val stateOnRestart = (repoAfterRestart.getNotifiedAlertState() as PreferenceReadState.Loaded).value
        assertTrue(stateOnRestart.notifiedThresholds.isEmpty())
        assertEquals(1, stateOnRestart.pendingOutbox.size)
        assertEquals(AlertDispatchStatus.PENDING, stateOnRestart.pendingOutbox.single().status)

        val tray = FakeNotificationTray()
        val restartSnap = (repoAfterRestart.getBackgroundAlertSnapshot() as BackgroundAlertSnapshotResult.Ready).snapshot
        val recovered = repoAfterRestart.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = restartSnap.configRevision,
            currentMonthOutcome = 6_500_000L,
            currentMonthKey = "1404-08",
            monthLabelProvider = { "آبان ۱۴۰۴" },
            canPostNotifications = { true },
            dispatcher = tray
        )

        assertTrue(recovered is AlertCommitResult.Committed)
        assertEquals(1, tray.visibleNotificationsById.size)
        assertEquals(
            PreferenceReadState.Loaded(NotifiedAlertState("1404-08", setOf(5_000_000L)), false),
            repoAfterRestart.getNotifiedAlertState()
        )
    }

    @Test
    fun processInterruptionAfterDispatchBeforeFinalization_retriesIdempotentlyWithoutDuplicateVisibleCards() = runTest {
        val rawDs = createRawDataStore("crash_after_dispatch_before_phase3")
        val ds = ControllableDataStore(rawDs)
        val cipher = TestAesGcmCipher()
        val repo = PreferencesRepository(ds, cipher, Mutex())

        assertEquals(SettingWriteResult.Success, repo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val snap = (repo.getBackgroundAlertSnapshot() as BackgroundAlertSnapshotResult.Ready).snapshot
        val tray = FakeNotificationTray()

        // Allow Phase 1 pending write (updateCalls + 1), fail Phase 3 finalization write (updateCalls + 2)
        ds.failUpdateOnCall = ds.updateCalls + 2

        val interruptedResult = repo.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = snap.configRevision,
            currentMonthOutcome = 8_000_000L,
            currentMonthKey = "1404-08",
            monthLabelProvider = { "آبان ۱۴۰۴" },
            canPostNotifications = { true },
            dispatcher = tray
        )

        assertTrue(interruptedResult is AlertCommitResult.PersistenceFailed)
        assertEquals(listOf(5_000_000L), (interruptedResult as AlertCommitResult.PersistenceFailed).submittedBeforeFailure)
        assertEquals(1, tray.dispatchHistory.size)
        assertEquals(1, tray.visibleNotificationsById.size)

        // Pending entry remains on disk because Phase 3 failed
        val midState = (repo.getNotifiedAlertState() as PreferenceReadState.Loaded).value
        assertEquals(1, midState.pendingOutbox.size)
        assertEquals(AlertDispatchStatus.PENDING, midState.pendingOutbox.single().status)

        // Retry succeeds cleanly and reuses the EXACT same notificationId -> STILL only 1 visible card!
        val retryResult = repo.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = snap.configRevision,
            currentMonthOutcome = 8_000_000L,
            currentMonthKey = "1404-08",
            monthLabelProvider = { "آبان ۱۴۰۴" },
            canPostNotifications = { true },
            dispatcher = tray
        )

        assertTrue(retryResult is AlertCommitResult.Committed)
        assertEquals(2, tray.dispatchHistory.size)
        assertEquals(tray.dispatchHistory[0].notificationId, tray.dispatchHistory[1].notificationId)
        assertEquals(1, tray.visibleNotificationsById.size)

        // Subsequent pass is a clean NoOp
        val thirdResult = repo.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = snap.configRevision,
            currentMonthOutcome = 8_000_000L,
            currentMonthKey = "1404-08",
            monthLabelProvider = { "آبان ۱۴۰۴" },
            canPostNotifications = { true },
            dispatcher = tray
        )
        assertEquals(AlertCommitResult.NoOp, thirdResult)
        assertEquals(2, tray.dispatchHistory.size)
    }

    @Test
    fun multipleThresholdsPartialFailure_marksSucceededAndRetriesOnlyFailedThreshold() = runTest {
        val rawDs = createRawDataStore("multi_threshold_partial_fail")
        val cipher = TestAesGcmCipher()
        val repo = PreferencesRepository(rawDs, cipher, Mutex())

        assertEquals(SettingWriteResult.Success, repo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        assertEquals(
            PreferenceWriteResult.Success,
            repo.saveSpendingAlertThresholds(listOf(5_000_000L, 10_000_000L, 20_000_000L))
        )

        val snap = (repo.getBackgroundAlertSnapshot() as BackgroundAlertSnapshotResult.Ready).snapshot

        // 5M succeeds, 10M fails transiently, 20M not exceeded yet (spend = 12M)
        var fail10M = true
        val tray = FakeNotificationTray { payload ->
            if (payload.thresholdToman == 10_000_000L && fail10M) {
                NotificationDispatchResult.Failed("TransientError")
            } else {
                NotificationDispatchResult.Submitted
            }
        }

        val first = repo.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = snap.configRevision,
            currentMonthOutcome = 12_000_000L,
            currentMonthKey = "1404-08",
            monthLabelProvider = { "آبان ۱۴۰۴" },
            canPostNotifications = { true },
            dispatcher = tray
        )

        assertTrue(first is AlertCommitResult.DispatchIncomplete)
        val incomplete = first as AlertCommitResult.DispatchIncomplete
        assertEquals(listOf(5_000_000L), incomplete.submittedThresholds)
        assertEquals(listOf(10_000_000L), incomplete.retryableFailures.map { it.thresholdToman })
        assertEquals(setOf(5_000_000L), incomplete.updatedState.notifiedThresholds)

        // Retry when 10M succeeds: ONLY 10M is dispatched (5M is NOT re-dispatched)
        fail10M = false
        val second = repo.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = snap.configRevision,
            currentMonthOutcome = 12_000_000L,
            currentMonthKey = "1404-08",
            monthLabelProvider = { "آبان ۱۴۰۴" },
            canPostNotifications = { true },
            dispatcher = tray
        )

        assertTrue(second is AlertCommitResult.Committed)
        val committed = second as AlertCommitResult.Committed
        assertEquals(listOf(10_000_000L), committed.submittedThresholds)
        assertEquals(setOf(5_000_000L, 10_000_000L), committed.updatedState.notifiedThresholds)
        assertTrue(committed.updatedState.pendingOutbox.isEmpty())
        assertEquals(2, tray.visibleNotificationsById.size)
        // Distinct deterministic IDs for 5M and 10M
        assertNotEquals(
            SpendingAlertNotifier.deterministicNotificationId("1404-08", 5_000_000L),
            SpendingAlertNotifier.deterministicNotificationId("1404-08", 10_000_000L)
        )
        // Distinct deterministic IDs across different months for the same threshold
        assertNotEquals(
            SpendingAlertNotifier.deterministicNotificationId("1404-08", 5_000_000L),
            SpendingAlertNotifier.deterministicNotificationId("1404-09", 5_000_000L)
        )
    }

    @Test
    fun notificationPermissionUnavailable_returnsPermissionDeniedWithoutMarkingSubmitted() = runTest {
        val rawDs = createRawDataStore("notif_permission_denied")
        val cipher = TestAesGcmCipher()
        val repo = PreferencesRepository(rawDs, cipher, Mutex())

        assertEquals(SettingWriteResult.Success, repo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, repo.saveBankSenders(listOf("BluBank")))
        assertEquals(PreferenceWriteResult.Success, repo.saveSpendingAlertThresholds(listOf(5_000_000L)))

        val tray = FakeNotificationTray()
        val deniedResult = BackgroundAlertProcessor.processIncomingMessages(
            incomingMessages = incomingBluSms(),
            prefsRepository = repo,
            readInboxTransactions = { _, _ -> listOf(sampleExpenseTx(1L, 7_000_000L)) },
            canPostNotifications = { false },
            dispatcher = tray,
            todayProvider = { fixedToday },
            monthRangeProvider = { fixedMonthRange }
        )

        assertEquals(AlertCommitResult.PermissionDenied, deniedResult)
        assertTrue(tray.dispatchHistory.isEmpty())
        assertEquals(PreferenceReadState.Missing(NotifiedAlertState()), repo.getNotifiedAlertState())

        // Once permission is granted, alert dispatches normally
        val grantedResult = BackgroundAlertProcessor.processIncomingMessages(
            incomingMessages = incomingBluSms(),
            prefsRepository = repo,
            readInboxTransactions = { _, _ -> listOf(sampleExpenseTx(1L, 7_000_000L)) },
            canPostNotifications = { true },
            dispatcher = tray,
            todayProvider = { fixedToday },
            monthRangeProvider = { fixedMonthRange }
        )
        assertTrue(grantedResult is AlertCommitResult.Committed)
        assertEquals(1, tray.visibleNotificationsById.size)
    }
}
