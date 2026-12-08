package com.bankmanaging.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.bankmanaging.app.model.DefaultSmsPatterns
import com.bankmanaging.app.model.SmsPattern
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "bank_managing_prefs")

/**
 * Process-wide serialization lock for all sensitive preference mutations, legacy migrations,
 * Keystore recovery operations, and background/foreground alert validation + commits.
 * Shared across foreground ViewModel and background BroadcastReceiver repository instances
 * inside the same process.
 *
 * Never acquired while collecting an indefinite DataStore Flow to prevent deadlocks.
 */
private val SharedSensitiveStorageMutex = Mutex()

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK
}

enum class SensitivePreferenceKey {
    BANK_SENDERS,
    SMS_PATTERNS,
    IGNORED_TRANSACTION_IDS,
    SPENDING_ALERT_THRESHOLDS,
    NOTIFIED_ALERT_STATE
}

sealed interface PreferenceReadState<out T> {
    /** Preference has never been saved; safe to use [defaultValue]. */
    data class Missing<T>(val defaultValue: T) : PreferenceReadState<T>

    /** Preference was successfully read and decoded. */
    data class Loaded<T>(
        val value: T,
        val wasLegacyPlaintext: Boolean = false
    ) : PreferenceReadState<T>

    /**
     * Preference exists on disk, but could not be decrypted or decoded.
     * The stored ciphertext is preserved untouched and is never replaced with defaults.
     */
    data class Unavailable(
        val key: SensitivePreferenceKey,
        val error: CryptoError? = null,
        val isDecodingError: Boolean = false
    ) : PreferenceReadState<Nothing>

    val isUnavailable: Boolean
        get() = this is Unavailable
}

sealed interface PreferenceWriteResult {
    data object Success : PreferenceWriteResult
    data class Failure(
        val key: SensitivePreferenceKey,
        val error: CryptoError? = null,
        val isStorageError: Boolean = false
    ) : PreferenceWriteResult
}

sealed interface SettingWriteResult {
    data object Success : SettingWriteResult
    data class Failure(val isStorageError: Boolean = true) : SettingWriteResult
}

sealed interface MigrationResult {
    data object NotNeeded : MigrationResult
    data class Migrated(val migratedCount: Int) : MigrationResult
    data class Failed(
        val failedKeys: Map<SensitivePreferenceKey, CryptoError>,
        val preservedPlaintextCount: Int,
        val isStorageError: Boolean = false
    ) : MigrationResult
}

sealed interface RecoveryResult {
    /** Sensitive DataStore entries were cleared and the Keystore key was cleanly removed. */
    data object Success : RecoveryResult

    /** Destructive recovery was invoked without explicit user confirmation. */
    data object ConfirmationRequired : RecoveryResult

    /**
     * Keystore preflight failed before any destructive operation occurred.
     * Both DataStore encrypted values and the Keystore entry remain untouched.
     */
    data class KeystoreUnavailableBeforeClear(val error: CryptoError) : RecoveryResult

    /**
     * DataStore clearing failed before Keystore key deletion.
     * The Keystore key was NOT deleted and original encrypted values remain untouched.
     */
    data object DataStoreClearFailed : RecoveryResult

    /**
     * DataStore encrypted entries were cleared and marked as pending key cleanup,
     * but deleting the Android Keystore key failed. Sensitive writes remain blocked
     * until [PreferencesRepository.retryPendingKeyCleanup] succeeds.
     */
    data class PartialKeyCleanupFailed(val error: CryptoError) : RecoveryResult

    /** An unexpected storage or runtime error interrupted recovery completion. */
    data class UnexpectedFailure(val error: CryptoError? = null) : RecoveryResult
}

data class NotifiedAlertState(
    val monthKey: String = "",
    val notifiedThresholds: Set<Long> = emptySet(),
    val pendingOutbox: List<PendingAlertNotification> = emptyList()
)

/**
 * Atomic, immutable snapshot of all sensitive encrypted preference domains, the persistent
 * recovery key-cleanup marker, the alert master toggle, and the monotonic configuration revision,
 * all derived from a single Jetpack DataStore [Preferences] emission.
 */
data class SensitivePreferencesSnapshot(
    val bankSenders: PreferenceReadState<List<String>>,
    val smsPatterns: PreferenceReadState<List<SmsPattern>>,
    val ignoredTransactionIds: PreferenceReadState<Set<Long>>,
    val spendingAlertThresholds: PreferenceReadState<List<Long>>,
    val notifiedAlertState: PreferenceReadState<NotifiedAlertState>,
    val pendingKeyCleanup: Boolean,
    val configRevision: Long,
    val spendingAlertsEnabled: Boolean = false
) {
    val unavailableKeys: Map<SensitivePreferenceKey, CryptoError?>
        get() {
            val map = linkedMapOf<SensitivePreferenceKey, CryptoError?>()
            if (bankSenders is PreferenceReadState.Unavailable) {
                map[bankSenders.key] = bankSenders.error
            }
            if (smsPatterns is PreferenceReadState.Unavailable) {
                map[smsPatterns.key] = smsPatterns.error
            }
            if (ignoredTransactionIds is PreferenceReadState.Unavailable) {
                map[ignoredTransactionIds.key] = ignoredTransactionIds.error
            }
            if (spendingAlertThresholds is PreferenceReadState.Unavailable) {
                map[spendingAlertThresholds.key] = spendingAlertThresholds.error
            }
            if (notifiedAlertState is PreferenceReadState.Unavailable) {
                map[notifiedAlertState.key] = notifiedAlertState.error
            }
            return map
        }

    val hasAnyUnavailable: Boolean
        get() = bankSenders.isUnavailable ||
            smsPatterns.isUnavailable ||
            ignoredTransactionIds.isUnavailable ||
            spendingAlertThresholds.isUnavailable ||
            notifiedAlertState.isUnavailable

    companion object {
        fun initialDefault(): SensitivePreferencesSnapshot = SensitivePreferencesSnapshot(
            bankSenders = PreferenceReadState.Missing(emptyList()),
            smsPatterns = PreferenceReadState.Missing(DefaultSmsPatterns.allDefaults),
            ignoredTransactionIds = PreferenceReadState.Missing(emptySet()),
            spendingAlertThresholds = PreferenceReadState.Missing(emptyList()),
            notifiedAlertState = PreferenceReadState.Missing(NotifiedAlertState()),
            pendingKeyCleanup = false,
            configRevision = 0L,
            spendingAlertsEnabled = false
        )
    }
}

data class BackgroundAlertSnapshot(
    val bankSenders: List<String>,
    val smsPatterns: List<SmsPattern>,
    val ignoredTransactionIds: Set<Long>,
    val usePersianDigits: Boolean,
    val alertsEnabled: Boolean,
    val thresholds: List<Long>,
    val notifiedState: NotifiedAlertState,
    val configRevision: Long
)

sealed interface BackgroundAlertSnapshotResult {
    data class Ready(val snapshot: BackgroundAlertSnapshot) : BackgroundAlertSnapshotResult
    data class Unavailable(val unavailableKeys: Map<SensitivePreferenceKey, CryptoError?>) : BackgroundAlertSnapshotResult
}

sealed interface AlertCommitResult {
    /** No thresholds needed notification and no pending outbox entries remained. */
    data object NoOp : AlertCommitResult

    /**
     * All due alerts were durably tracked in the encrypted outbox, submitted to Android's
     * NotificationManager without synchronous exceptions, and finalized in encrypted history.
     * Note: Android does not provide synchronous confirmation that the user saw the notification.
     */
    data class Committed(
        val submittedThresholds: List<Long>,
        val updatedState: NotifiedAlertState
    ) : AlertCommitResult {
        val newlyNotifiedThresholds: List<Long> get() = submittedThresholds
    }

    /**
     * Pending alerts were persisted before dispatch, but one or more synchronous dispatch attempts
     * failed. Failed alerts remain encrypted in [retryableFailures] and are NOT marked submitted.
     */
    data class DispatchIncomplete(
        val submittedThresholds: List<Long>,
        val retryableFailures: List<PendingAlertNotification>,
        val updatedState: NotifiedAlertState
    ) : AlertCommitResult

    /** Notification permission was unavailable; no notifications were dispatched or marked submitted. */
    data object PermissionDenied : AlertCommitResult

    /** Spending alerts are disabled or no thresholds exist in the live configuration. */
    data object Disabled : AlertCommitResult

    /**
     * Alert-relevant configuration changed (via recovery or a settings edit) after the preliminary
     * snapshot was read; alert processing aborted safely without dispatching stale notifications.
     */
    data class AbortedStaleConfiguration(
        val expectedRevision: Long,
        val currentRevision: Long
    ) : AlertCommitResult

    /** Recovery key cleanup is currently pending; alert processing aborted safely. */
    data object AbortedPendingKeyCleanup : AlertCommitResult

    /** One or more required sensitive preferences are currently unavailable. */
    data class AbortedUnavailable(
        val unavailableKeys: Map<SensitivePreferenceKey, CryptoError?>
    ) : AlertCommitResult

    /**
     * Encrypted notification state persistence failed (either before dispatch or during
     * post-dispatch finalization). Pre-dispatch failures have an empty [submittedBeforeFailure].
     */
    data class PersistenceFailed(
        val failure: PreferenceWriteResult.Failure,
        val submittedBeforeFailure: List<Long> = emptyList()
    ) : AlertCommitResult
}

/**
 * Persists user preferences in Android DataStore.
 *
 * Ordinary UI settings (theme mode, Persian digits toggle, alert switch) are stored directly
 * in DataStore Preferences (which is not encrypted by default). Financial-privacy preferences
 * (bank senders, custom SMS patterns, ignored transaction IDs, spending alert thresholds, and
 * triggered alert history) are encrypted at rest with Android Keystore AES-256-GCM via
 * [SensitiveDataCipher] ([KeystoreCrypto] in production) before being committed to DataStore.
 *
 * Guarantees:
 * - All sensitive read states and [Keys.RECOVERY_KEY_CLEANUP_PENDING] are derived atomically
 *   from a single DataStore [Preferences] emission via [sensitivePreferencesSnapshot].
 * - Missing preferences are always distinguished from decryption or decoding failures.
 * - Unreadable encrypted values are never silently overwritten, deleted, or replaced with defaults.
 * - Save operations fail explicitly if encryption fails and never fall back to plaintext writes.
 * - Legacy plaintext migration is atomic: if any key fails to encrypt, original values remain intact.
 * - Destructive recovery clears DataStore BEFORE deleting the Keystore key, persists a pending
 *   key-cleanup marker across interruptions, and serializes against concurrent sensitive mutations.
 * - Final spending-alert validation, history commit, and notification dispatch execute inside a
 *   narrowly scoped critical section protected by [mutationMutex] and guarded by [Keys.SENSITIVE_CONFIG_REVISION].
 */
class PreferencesRepository(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SensitiveDataCipher = KeystoreCrypto,
    private val mutationMutex: Mutex = SharedSensitiveStorageMutex
) {

    constructor(
        context: Context,
        cipher: SensitiveDataCipher = KeystoreCrypto
    ) : this(context.dataStore, cipher, SharedSensitiveStorageMutex)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    internal object Keys {
        // Sensitive financial-privacy keys (encrypted at rest via SensitiveDataCipher)
        val BANK_SENDERS = stringPreferencesKey("bank_senders_json")
        val SMS_PATTERNS = stringPreferencesKey("sms_patterns_json")
        val IGNORED_TX_IDS = stringPreferencesKey("ignored_transaction_ids_json")
        val SPENDING_ALERT_THRESHOLDS = stringPreferencesKey("spending_alert_thresholds_json")
        val NOTIFIED_MONTH_KEY = stringPreferencesKey("notified_alert_month_key")
        val NOTIFIED_THRESHOLDS = stringPreferencesKey("notified_alert_thresholds_json")
        val ALERT_NOTIFICATION_OUTBOX = stringPreferencesKey("alert_notification_outbox_json")

        // Persistent marker set atomically during recovery until Keystore key deletion finishes
        val RECOVERY_KEY_CLEANUP_PENDING = booleanPreferencesKey("recovery_key_cleanup_pending")

        // Monotonic configuration revision incremented on every alert-relevant setting edit or recovery.
        // Never cleared during recovery so pre-recovery snapshots are permanently invalidated.
        val SENSITIVE_CONFIG_REVISION = longPreferencesKey("sensitive_config_revision")

        // Ordinary UI / display preferences (stored directly in DataStore)
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val PERSIAN_DIGITS = booleanPreferencesKey("use_persian_digits")
        val SPENDING_ALERTS_ENABLED = booleanPreferencesKey("spending_alerts_enabled")
    }

    private data class SensitiveKeySpec(
        val prefKey: Preferences.Key<String>,
        val logicalKey: SensitivePreferenceKey
    )

    private val sensitiveKeySpecs = listOf(
        SensitiveKeySpec(Keys.BANK_SENDERS, SensitivePreferenceKey.BANK_SENDERS),
        SensitiveKeySpec(Keys.SMS_PATTERNS, SensitivePreferenceKey.SMS_PATTERNS),
        SensitiveKeySpec(Keys.IGNORED_TX_IDS, SensitivePreferenceKey.IGNORED_TRANSACTION_IDS),
        SensitiveKeySpec(Keys.SPENDING_ALERT_THRESHOLDS, SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS),
        SensitiveKeySpec(Keys.NOTIFIED_MONTH_KEY, SensitivePreferenceKey.NOTIFIED_ALERT_STATE),
        SensitiveKeySpec(Keys.NOTIFIED_THRESHOLDS, SensitivePreferenceKey.NOTIFIED_ALERT_STATE),
        SensitiveKeySpec(Keys.ALERT_NOTIFICATION_OUTBOX, SensitivePreferenceKey.NOTIFIED_ALERT_STATE)
    )

    /**
     * Unified, atomic flow deriving all sensitive preference states, [SensitivePreferencesSnapshot.pendingKeyCleanup],
     * and [SensitivePreferencesSnapshot.configRevision] from ONE DataStore [Preferences] emission.
     *
     * Does NOT acquire [mutationMutex] while collecting.
     */
    val sensitivePreferencesSnapshot: Flow<SensitivePreferencesSnapshot> = dataStore.data.map { prefs ->
        buildSensitiveSnapshot(prefs)
    }.distinctUntilChanged()

    val bankSendersState: Flow<PreferenceReadState<List<String>>> =
        sensitivePreferencesSnapshot.map { it.bankSenders }.distinctUntilChanged()

    val smsPatternsState: Flow<PreferenceReadState<List<SmsPattern>>> =
        sensitivePreferencesSnapshot.map { it.smsPatterns }.distinctUntilChanged()

    val ignoredTransactionIdsState: Flow<PreferenceReadState<Set<Long>>> =
        sensitivePreferencesSnapshot.map { it.ignoredTransactionIds }.distinctUntilChanged()

    val spendingAlertThresholdsState: Flow<PreferenceReadState<List<Long>>> =
        sensitivePreferencesSnapshot.map { it.spendingAlertThresholds }.distinctUntilChanged()

    val notifiedAlertState: Flow<PreferenceReadState<NotifiedAlertState>> =
        sensitivePreferencesSnapshot.map { it.notifiedAlertState }.distinctUntilChanged()

    val pendingKeyCleanup: Flow<Boolean> =
        sensitivePreferencesSnapshot.map { it.pendingKeyCleanup }.distinctUntilChanged()

    val themeMode: Flow<ThemeMode> = dataStore.data.map { prefs ->
        when (prefs[Keys.THEME_MODE]) {
            ThemeMode.LIGHT.name -> ThemeMode.LIGHT
            ThemeMode.DARK.name -> ThemeMode.DARK
            else -> ThemeMode.SYSTEM
        }
    }.distinctUntilChanged()

    val usePersianDigits: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[Keys.PERSIAN_DIGITS] ?: true
    }.distinctUntilChanged()

    val spendingAlertsEnabled: Flow<Boolean> =
        sensitivePreferencesSnapshot.map { it.spendingAlertsEnabled }.distinctUntilChanged()

    /**
     * Atomically migrates any legacy plaintext sensitive values in DataStore to AES-256-GCM
     * encrypted format without losing existing user data.
     *
     * - Serialized via [mutationMutex] against concurrent writes, alerts, and recovery.
     * - Blocked while [Keys.RECOVERY_KEY_CLEANUP_PENDING] is set.
     * - Already encrypted values (starting with "enc:") are never re-encrypted or modified.
     * - Failed decryptions are never misclassified as legacy plaintext.
     * - All legacy values are encrypted in memory first; if any encryption fails, DataStore is
     *   not edited and every original plaintext value is preserved untouched.
     */
    suspend fun migrateLegacySensitivePrefsIfNeeded(): MigrationResult = mutationMutex.withLock {
        val currentPrefs = readCurrentPrefsOrNull() ?: return@withLock MigrationResult.Failed(
            failedKeys = emptyMap(),
            preservedPlaintextCount = 0,
            isStorageError = true
        )

        if (currentPrefs[Keys.RECOVERY_KEY_CLEANUP_PENDING] == true) {
            return@withLock MigrationResult.Failed(
                failedKeys = mapOf(SensitivePreferenceKey.BANK_SENDERS to CryptoError.RecoveryPending),
                preservedPlaintextCount = 0
            )
        }

        val candidates = mutableListOf<Triple<SensitiveKeySpec, String, String>>()
        for (spec in sensitiveKeySpecs) {
            val existing = currentPrefs[spec.prefKey] ?: continue
            if (existing.isBlank() || cipher.isEncryptedValue(existing)) continue

            val payloadToEncrypt = if (spec.prefKey == Keys.SMS_PATTERNS) {
                val parsed = try {
                    json.decodeFromString<List<SmsPattern>>(existing)
                } catch (_: SerializationException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (parsed != null) {
                    json.encodeToString(sanitizePatternsForStorage(parsed))
                } else {
                    existing
                }
            } else {
                existing
            }
            candidates.add(Triple(spec, existing, payloadToEncrypt))
        }

        if (candidates.isEmpty()) {
            return@withLock MigrationResult.NotNeeded
        }

        // Never silently create a replacement key if encrypted entries already exist in DataStore.
        val hasExistingEncryptedEntries = hasAnyEncryptedEntry(currentPrefs)
        val allowCreateKey = !hasExistingEncryptedEntries

        val encryptedByKey = linkedMapOf<Preferences.Key<String>, Pair<String, String>>()
        val failedKeys = linkedMapOf<SensitivePreferenceKey, CryptoError>()

        for ((spec, originalPlaintext, payloadToEncrypt) in candidates) {
            when (val result = cipher.encrypt(payloadToEncrypt, allowCreateKey = allowCreateKey)) {
                is EncryptResult.Success -> {
                    encryptedByKey[spec.prefKey] = originalPlaintext to result.encodedValue
                }
                is EncryptResult.Failure -> {
                    failedKeys[spec.logicalKey] = result.error
                }
            }
        }

        if (failedKeys.isNotEmpty()) {
            return@withLock MigrationResult.Failed(
                failedKeys = failedKeys,
                preservedPlaintextCount = candidates.size
            )
        }

        return@withLock try {
            var appliedCount = 0
            dataStore.edit { mutablePrefs ->
                for ((prefKey, pair) in encryptedByKey) {
                    val (expectedOriginal, encryptedValue) = pair
                    if (mutablePrefs[prefKey] == expectedOriginal) {
                        mutablePrefs[prefKey] = encryptedValue
                        appliedCount++
                    }
                }
                if (appliedCount > 0) {
                    val currentRev = mutablePrefs[Keys.SENSITIVE_CONFIG_REVISION] ?: 0L
                    mutablePrefs[Keys.SENSITIVE_CONFIG_REVISION] = currentRev + 1L
                }
            }
            if (appliedCount == 0) MigrationResult.NotNeeded else MigrationResult.Migrated(appliedCount)
        } catch (_: IOException) {
            MigrationResult.Failed(
                failedKeys = emptyMap(),
                preservedPlaintextCount = candidates.size,
                isStorageError = true
            )
        } catch (_: RuntimeException) {
            MigrationResult.Failed(
                failedKeys = emptyMap(),
                preservedPlaintextCount = candidates.size,
                isStorageError = true
            )
        }
    }

    suspend fun getNotifiedAlertState(): PreferenceReadState<NotifiedAlertState> = mutationMutex.withLock {
        val prefs = readCurrentPrefsOrNull() ?: return@withLock PreferenceReadState.Unavailable(
            key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
            error = null,
            isDecodingError = false
        )
        if (prefs[Keys.RECOVERY_KEY_CLEANUP_PENDING] == true) {
            return@withLock PreferenceReadState.Unavailable(
                key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                error = CryptoError.RecoveryPending
            )
        }
        readNotifiedAlertState(prefs)
    }

    /**
     * Reads a consistent, mutex-coordinated preliminary snapshot for background SMS processing.
     *
     * Callers MUST NOT treat this snapshot as authorization to send notifications later; they
     * MUST revalidate and commit through [evaluateAndCommitSpendingAlerts] using the returned
     * [BackgroundAlertSnapshot.configRevision].
     */
    suspend fun getBackgroundAlertSnapshot(): BackgroundAlertSnapshotResult = mutationMutex.withLock {
        val prefs = readCurrentPrefsOrNull() ?: return@withLock BackgroundAlertSnapshotResult.Unavailable(
            mapOf(SensitivePreferenceKey.BANK_SENDERS to null)
        )
        buildBackgroundAlertSnapshot(prefs)
    }

    /**
     * Narrowly scoped, mutex-protected critical section implementing a reliable encrypted
     * two-phase notification outbox:
     *
     * 1. Revalidates live DataStore state, [Keys.RECOVERY_KEY_CLEANUP_PENDING], all five encrypted
     *    sensitive domains, and [Keys.SENSITIVE_CONFIG_REVISION] against [expectedConfigRevision].
     * 2. Computes newly exceeded and previously pending/retryable thresholds from live state.
     * 3. Phase 1: Durably persists encrypted [AlertDispatchStatus.PENDING] outbox entries BEFORE
     *    attempting notification dispatch.
     * 4. Phase 2: Submits notifications using deterministic IDs via injectable [dispatcher] without
     *    silently swallowing dispatch errors.
     * 5. Phase 3: Durably finalizes submitted thresholds in encrypted history and retains any
     *    failed notifications as [AlertDispatchStatus.RETRYABLE_FAILURE] in the encrypted outbox.
     *
     * Preliminary SMS scanning and parsing MUST occur BEFORE invoking this method so [mutationMutex]
     * is never held during expensive inbox I/O.
     */
    suspend fun evaluateAndCommitSpendingAlerts(
        expectedConfigRevision: Long,
        currentMonthOutcome: Long,
        currentMonthKey: String,
        monthLabelProvider: (persianDigits: Boolean) -> String,
        canPostNotifications: () -> Boolean,
        dispatcher: SpendingAlertNotificationDispatcher
    ): AlertCommitResult = mutationMutex.withLock {
        val currentPrefs = readCurrentPrefsOrNull() ?: return@withLock AlertCommitResult.AbortedUnavailable(
            mapOf(SensitivePreferenceKey.BANK_SENDERS to null)
        )

        if (currentPrefs[Keys.RECOVERY_KEY_CLEANUP_PENDING] == true) {
            return@withLock AlertCommitResult.AbortedPendingKeyCleanup
        }

        val liveSnapshot = when (val snap = buildBackgroundAlertSnapshot(currentPrefs)) {
            is BackgroundAlertSnapshotResult.Ready -> snap.snapshot
            is BackgroundAlertSnapshotResult.Unavailable -> {
                return@withLock AlertCommitResult.AbortedUnavailable(snap.unavailableKeys)
            }
        }

        // Fail closed if recovery or any alert-relevant setting changed since preliminary read
        if (liveSnapshot.configRevision != expectedConfigRevision) {
            return@withLock AlertCommitResult.AbortedStaleConfiguration(
                expectedRevision = expectedConfigRevision,
                currentRevision = liveSnapshot.configRevision
            )
        }

        if (!liveSnapshot.alertsEnabled || liveSnapshot.thresholds.isEmpty()) {
            return@withLock AlertCommitResult.Disabled
        }

        val decision = SpendingAlertNotifier.computePendingAlertDecision(
            currentMonthOutcome = currentMonthOutcome,
            currentMonthKey = currentMonthKey,
            alertsEnabled = liveSnapshot.alertsEnabled,
            thresholds = liveSnapshot.thresholds,
            notifiedState = liveSnapshot.notifiedState
        )

        if (decision.pendingToDispatch.isEmpty()) {
            if (decision.requiresStateCleanup) {
                when (
                    val cleanupWrite = saveNotifiedAlertStateLocked(
                        currentPrefs = currentPrefs,
                        monthKey = currentMonthKey,
                        notifiedThresholds = decision.activeSubmittedThresholds,
                        pendingOutbox = emptyList()
                    )
                ) {
                    is PreferenceWriteResult.Success -> Unit
                    is PreferenceWriteResult.Failure -> {
                        return@withLock AlertCommitResult.PersistenceFailed(cleanupWrite)
                    }
                }
            }
            return@withLock AlertCommitResult.NoOp
        }

        if (!canPostNotifications()) {
            return@withLock AlertCommitResult.PermissionDenied
        }

        // Phase 1: Persist PENDING outbox entries encrypted BEFORE attempting any dispatch.
        // If this fails, zero notifications are dispatched. If the process terminates after this
        // step, pending entries remain detectable and retryable on the next safe pass.
        when (
            val pendingWrite = saveNotifiedAlertStateLocked(
                currentPrefs = currentPrefs,
                monthKey = currentMonthKey,
                notifiedThresholds = decision.activeSubmittedThresholds,
                pendingOutbox = decision.pendingToDispatch
            )
        ) {
            is PreferenceWriteResult.Success -> Unit
            is PreferenceWriteResult.Failure -> {
                return@withLock AlertCommitResult.PersistenceFailed(pendingWrite)
            }
        }

        // Phase 2: Dispatch each pending notification with its deterministic ID while still holding
        // mutationMutex so recovery or settings mutations cannot interleave mid-dispatch.
        val monthLabel = monthLabelProvider(liveSnapshot.usePersianDigits)
        val newlySubmitted = mutableListOf<Long>()
        val remainingOutbox = mutableListOf<PendingAlertNotification>()

        for (entry in decision.pendingToDispatch) {
            val payload = SpendingAlertNotificationPayload(
                notificationId = entry.notificationId,
                monthKey = entry.monthKey,
                monthLabel = monthLabel,
                thresholdToman = entry.thresholdToman,
                currentMonthOutcomeToman = currentMonthOutcome,
                persianDigits = liveSnapshot.usePersianDigits
            )
            val dispatchResult = try {
                dispatcher.dispatch(payload)
            } catch (e: RuntimeException) {
                NotificationDispatchResult.Failed(e::class.java.simpleName)
            }
            when (dispatchResult) {
                is NotificationDispatchResult.Submitted -> {
                    newlySubmitted.add(entry.thresholdToman)
                }
                is NotificationDispatchResult.PermissionDenied,
                is NotificationDispatchResult.Failed -> {
                    remainingOutbox.add(
                        entry.copy(
                            status = AlertDispatchStatus.RETRYABLE_FAILURE,
                            attemptCount = entry.attemptCount + 1,
                            lastOutcomeToman = currentMonthOutcome
                        )
                    )
                }
            }
        }

        // Phase 3: Finalize submitted thresholds in encrypted history and retain retryable failures.
        val prefsAfterPending = readCurrentPrefsOrNull()
            ?: return@withLock AlertCommitResult.PersistenceFailed(
                failure = PreferenceWriteResult.Failure(
                    key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                    error = null,
                    isStorageError = true
                ),
                submittedBeforeFailure = newlySubmitted
            )

        val finalState = NotifiedAlertState(
            monthKey = currentMonthKey,
            notifiedThresholds = decision.activeSubmittedThresholds + newlySubmitted,
            pendingOutbox = remainingOutbox
        )
        when (
            val finalizeWrite = saveNotifiedAlertStateLocked(
                currentPrefs = prefsAfterPending,
                monthKey = finalState.monthKey,
                notifiedThresholds = finalState.notifiedThresholds,
                pendingOutbox = finalState.pendingOutbox
            )
        ) {
            is PreferenceWriteResult.Success -> Unit
            is PreferenceWriteResult.Failure -> {
                return@withLock AlertCommitResult.PersistenceFailed(
                    failure = finalizeWrite,
                    submittedBeforeFailure = newlySubmitted
                )
            }
        }

        if (remainingOutbox.isEmpty()) {
            AlertCommitResult.Committed(
                submittedThresholds = newlySubmitted,
                updatedState = finalState
            )
        } else {
            AlertCommitResult.DispatchIncomplete(
                submittedThresholds = newlySubmitted,
                retryableFailures = remainingOutbox,
                updatedState = finalState
            )
        }
    }

    suspend fun saveBankSenders(senders: List<String>): PreferenceWriteResult {
        return writeSensitive(
            prefKey = Keys.BANK_SENDERS,
            logicalKey = SensitivePreferenceKey.BANK_SENDERS,
            plaintext = json.encodeToString(senders)
        )
    }

    suspend fun saveSmsPatterns(patterns: List<SmsPattern>): PreferenceWriteResult {
        val sanitized = sanitizePatternsForStorage(patterns)
        return writeSensitive(
            prefKey = Keys.SMS_PATTERNS,
            logicalKey = SensitivePreferenceKey.SMS_PATTERNS,
            plaintext = json.encodeToString(sanitized)
        )
    }

    suspend fun setThemeMode(mode: ThemeMode): SettingWriteResult {
        return try {
            dataStore.edit { prefs ->
                prefs[Keys.THEME_MODE] = mode.name
            }
            SettingWriteResult.Success
        } catch (_: IOException) {
            SettingWriteResult.Failure(isStorageError = true)
        } catch (_: RuntimeException) {
            SettingWriteResult.Failure(isStorageError = true)
        }
    }

    /**
     * Digit formatting affects notification text formatted in [BackgroundAlertSnapshot], so updates
     * serialize under [mutationMutex] and atomically advance [Keys.SENSITIVE_CONFIG_REVISION].
     */
    suspend fun setUsePersianDigits(enabled: Boolean): SettingWriteResult = mutationMutex.withLock {
        try {
            dataStore.edit { prefs ->
                prefs[Keys.PERSIAN_DIGITS] = enabled
                val currentRev = prefs[Keys.SENSITIVE_CONFIG_REVISION] ?: 0L
                prefs[Keys.SENSITIVE_CONFIG_REVISION] = currentRev + 1L
            }
            SettingWriteResult.Success
        } catch (_: IOException) {
            SettingWriteResult.Failure(isStorageError = true)
        } catch (_: RuntimeException) {
            SettingWriteResult.Failure(isStorageError = true)
        }
    }

    suspend fun saveIgnoredTransactionIds(ids: Set<Long>): PreferenceWriteResult {
        return writeSensitive(
            prefKey = Keys.IGNORED_TX_IDS,
            logicalKey = SensitivePreferenceKey.IGNORED_TRANSACTION_IDS,
            plaintext = json.encodeToString(ids.toList())
        )
    }

    /**
     * Atomically persists [Keys.SPENDING_ALERTS_ENABLED] and increments [Keys.SENSITIVE_CONFIG_REVISION]
     * inside a single DataStore edit under the process-wide [mutationMutex], preventing races with
     * background alert evaluation and Keystore recovery.
     */
    suspend fun setSpendingAlertsEnabled(enabled: Boolean): SettingWriteResult = mutationMutex.withLock {
        try {
            dataStore.edit { prefs ->
                prefs[Keys.SPENDING_ALERTS_ENABLED] = enabled
                val currentRev = prefs[Keys.SENSITIVE_CONFIG_REVISION] ?: 0L
                prefs[Keys.SENSITIVE_CONFIG_REVISION] = currentRev + 1L
            }
            SettingWriteResult.Success
        } catch (_: IOException) {
            SettingWriteResult.Failure(isStorageError = true)
        } catch (_: RuntimeException) {
            SettingWriteResult.Failure(isStorageError = true)
        }
    }

    suspend fun saveSpendingAlertThresholds(thresholds: List<Long>): PreferenceWriteResult {
        val sortedUnique = thresholds.filter { it > 0L }.distinct().sorted()
        return writeSensitive(
            prefKey = Keys.SPENDING_ALERT_THRESHOLDS,
            logicalKey = SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS,
            plaintext = json.encodeToString(sortedUnique)
        )
    }

    suspend fun saveNotifiedAlertState(
        monthKey: String,
        notifiedThresholds: Set<Long>,
        pendingOutbox: List<PendingAlertNotification> = emptyList()
    ): PreferenceWriteResult = mutationMutex.withLock {
        val currentPrefs = readCurrentPrefsOrNull() ?: return@withLock PreferenceWriteResult.Failure(
            key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
            error = null,
            isStorageError = true
        )
        saveNotifiedAlertStateLocked(
            currentPrefs = currentPrefs,
            monthKey = monthKey,
            notifiedThresholds = notifiedThresholds,
            pendingOutbox = pendingOutbox
        )
    }

    /**
     * Atomically removes [threshold] from the persisted notified alert history and pending outbox
     * if present, under [mutationMutex], without overwriting unavailable/corrupted history.
     */
    suspend fun removeNotifiedThresholdIfPresent(threshold: Long): PreferenceWriteResult = mutationMutex.withLock {
        val currentPrefs = readCurrentPrefsOrNull() ?: return@withLock PreferenceWriteResult.Failure(
            key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
            error = null,
            isStorageError = true
        )
        if (currentPrefs[Keys.RECOVERY_KEY_CLEANUP_PENDING] == true) {
            return@withLock PreferenceWriteResult.Failure(
                key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                error = CryptoError.RecoveryPending
            )
        }
        return@withLock when (val state = readNotifiedAlertState(currentPrefs)) {
            is PreferenceReadState.Loaded -> {
                val hasSubmitted = threshold in state.value.notifiedThresholds
                val hasPending = state.value.pendingOutbox.any { it.thresholdToman == threshold }
                if (!hasSubmitted && !hasPending) {
                    PreferenceWriteResult.Success
                } else {
                    saveNotifiedAlertStateLocked(
                        currentPrefs = currentPrefs,
                        monthKey = state.value.monthKey,
                        notifiedThresholds = state.value.notifiedThresholds - threshold,
                        pendingOutbox = state.value.pendingOutbox.filterNot { it.thresholdToman == threshold }
                    )
                }
            }
            is PreferenceReadState.Missing -> PreferenceWriteResult.Success
            is PreferenceReadState.Unavailable -> PreferenceWriteResult.Failure(
                key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                error = state.error
            )
        }
    }

    /**
     * Safe, user-confirmed recovery for unrecoverable encrypted sensitive preferences.
     *
     * Operation order guarantees that the Android Keystore key is NEVER deleted before
     * encrypted DataStore entries have been atomically cleared:
     * 1. Require explicit [userConfirmed] == true.
     * 2. Serialize against concurrent sensitive writes, migrations, and alert commits via [mutationMutex].
     * 3. If a prior recovery already cleared DataStore and left key cleanup pending, resume
     *    idempotently at step 6.
     * 4. Perform a non-destructive Keystore accessibility preflight before clearing DataStore.
     * 5. Atomically remove all sensitive DataStore keys, persist [Keys.RECOVERY_KEY_CLEANUP_PENDING] = true,
     *    and increment [Keys.SENSITIVE_CONFIG_REVISION] while preserving ordinary UI settings.
     * 6. Delete the Keystore key alias, clear [Keys.RECOVERY_KEY_CLEANUP_PENDING], and increment
     *    [Keys.SENSITIVE_CONFIG_REVISION].
     */
    suspend fun resetUnrecoverableSensitivePreferences(
        userConfirmed: Boolean
    ): RecoveryResult {
        if (!userConfirmed) {
            return RecoveryResult.ConfirmationRequired
        }

        return mutationMutex.withLock {
            val currentPrefs = try {
                dataStore.data.first()
            } catch (_: IOException) {
                return@withLock RecoveryResult.DataStoreClearFailed
            } catch (_: RuntimeException) {
                return@withLock RecoveryResult.UnexpectedFailure()
            }

            // If DataStore was already cleared in an earlier partial/interrupted recovery,
            // resume directly with Keystore key cleanup without risking extra mutations.
            if (currentPrefs[Keys.RECOVERY_KEY_CLEANUP_PENDING] == true) {
                return@withLock completePendingKeyCleanupLocked()
            }

            // Non-destructive preflight: do not clear DataStore if Keystore is not accessible.
            when (val preflight = cipher.checkKeystoreAccessibleForCleanup()) {
                is KeyResetResult.Failure -> {
                    return@withLock RecoveryResult.KeystoreUnavailableBeforeClear(preflight.error)
                }
                is KeyResetResult.Success -> Unit
            }

            // Clear all encrypted sensitive keys, mark pending key cleanup, and advance config revision
            // atomically. If this fails, Keystore key is untouched and original encrypted values remain intact.
            try {
                dataStore.edit { prefs ->
                    for (spec in sensitiveKeySpecs) {
                        prefs.remove(spec.prefKey)
                    }
                    prefs[Keys.RECOVERY_KEY_CLEANUP_PENDING] = true
                    val currentRev = prefs[Keys.SENSITIVE_CONFIG_REVISION] ?: 0L
                    prefs[Keys.SENSITIVE_CONFIG_REVISION] = currentRev + 1L
                }
            } catch (_: IOException) {
                return@withLock RecoveryResult.DataStoreClearFailed
            } catch (_: RuntimeException) {
                return@withLock RecoveryResult.DataStoreClearFailed
            }

            completePendingKeyCleanupLocked()
        }
    }

    /**
     * Safely and idempotently retries Keystore key cleanup after a partial recovery or
     * process interruption between DataStore clearing and Keystore key deletion.
     */
    suspend fun retryPendingKeyCleanup(): RecoveryResult = mutationMutex.withLock {
        val currentPrefs = try {
            dataStore.data.first()
        } catch (_: IOException) {
            return@withLock RecoveryResult.UnexpectedFailure()
        } catch (_: RuntimeException) {
            return@withLock RecoveryResult.UnexpectedFailure()
        }

        if (currentPrefs[Keys.RECOVERY_KEY_CLEANUP_PENDING] != true) {
            return@withLock RecoveryResult.Success
        }

        completePendingKeyCleanupLocked()
    }

    private suspend fun completePendingKeyCleanupLocked(): RecoveryResult {
        when (val resetKeyResult = cipher.resetKey()) {
            is KeyResetResult.Failure -> {
                return RecoveryResult.PartialKeyCleanupFailed(resetKeyResult.error)
            }
            is KeyResetResult.Success -> Unit
        }

        return try {
            dataStore.edit { prefs ->
                prefs.remove(Keys.RECOVERY_KEY_CLEANUP_PENDING)
                val currentRev = prefs[Keys.SENSITIVE_CONFIG_REVISION] ?: 0L
                prefs[Keys.SENSITIVE_CONFIG_REVISION] = currentRev + 1L
            }
            RecoveryResult.Success
        } catch (_: IOException) {
            RecoveryResult.UnexpectedFailure(CryptoError.RecoveryPending)
        } catch (_: RuntimeException) {
            RecoveryResult.UnexpectedFailure(CryptoError.RecoveryPending)
        }
    }

    /**
     * Internal lock-aware helper for persisting notification deduplication history and encrypted
     * pending/retryable outbox state. MUST ONLY be invoked while [mutationMutex] is already held.
     */
    private suspend fun saveNotifiedAlertStateLocked(
        currentPrefs: Preferences,
        monthKey: String,
        notifiedThresholds: Set<Long>,
        pendingOutbox: List<PendingAlertNotification> = emptyList()
    ): PreferenceWriteResult {
        if (currentPrefs[Keys.RECOVERY_KEY_CLEANUP_PENDING] == true) {
            return PreferenceWriteResult.Failure(
                key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                error = CryptoError.RecoveryPending
            )
        }

        // Preserve undecryptable ciphertext rather than overwriting it silently.
        checkExistingNotCorrupted(currentPrefs[Keys.NOTIFIED_MONTH_KEY])?.let { error ->
            return PreferenceWriteResult.Failure(SensitivePreferenceKey.NOTIFIED_ALERT_STATE, error)
        }
        checkExistingNotCorrupted(currentPrefs[Keys.NOTIFIED_THRESHOLDS])?.let { error ->
            return PreferenceWriteResult.Failure(SensitivePreferenceKey.NOTIFIED_ALERT_STATE, error)
        }
        checkExistingNotCorrupted(currentPrefs[Keys.ALERT_NOTIFICATION_OUTBOX])?.let { error ->
            return PreferenceWriteResult.Failure(SensitivePreferenceKey.NOTIFIED_ALERT_STATE, error)
        }

        val allowCreateKey = !hasAnyEncryptedEntry(currentPrefs)
        val encMonth = when (val res = cipher.encrypt(monthKey, allowCreateKey = allowCreateKey)) {
            is EncryptResult.Success -> res.encodedValue
            is EncryptResult.Failure -> {
                return PreferenceWriteResult.Failure(SensitivePreferenceKey.NOTIFIED_ALERT_STATE, res.error)
            }
        }
        val encThresholds = when (
            val res = cipher.encrypt(json.encodeToString(notifiedThresholds.toList()), allowCreateKey = allowCreateKey)
        ) {
            is EncryptResult.Success -> res.encodedValue
            is EncryptResult.Failure -> {
                return PreferenceWriteResult.Failure(SensitivePreferenceKey.NOTIFIED_ALERT_STATE, res.error)
            }
        }
        val encOutbox = if (pendingOutbox.isEmpty()) {
            null
        } else {
            when (
                val res = cipher.encrypt(json.encodeToString(pendingOutbox), allowCreateKey = allowCreateKey)
            ) {
                is EncryptResult.Success -> res.encodedValue
                is EncryptResult.Failure -> {
                    return PreferenceWriteResult.Failure(SensitivePreferenceKey.NOTIFIED_ALERT_STATE, res.error)
                }
            }
        }

        return try {
            dataStore.edit { prefs ->
                prefs[Keys.NOTIFIED_MONTH_KEY] = encMonth
                prefs[Keys.NOTIFIED_THRESHOLDS] = encThresholds
                if (encOutbox == null) {
                    prefs.remove(Keys.ALERT_NOTIFICATION_OUTBOX)
                } else {
                    prefs[Keys.ALERT_NOTIFICATION_OUTBOX] = encOutbox
                }
            }
            PreferenceWriteResult.Success
        } catch (_: IOException) {
            PreferenceWriteResult.Failure(
                key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                error = null,
                isStorageError = true
            )
        } catch (_: RuntimeException) {
            PreferenceWriteResult.Failure(
                key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                error = null,
                isStorageError = true
            )
        }
    }

    private suspend fun writeSensitive(
        prefKey: Preferences.Key<String>,
        logicalKey: SensitivePreferenceKey,
        plaintext: String
    ): PreferenceWriteResult = mutationMutex.withLock {
        val currentPrefs = readCurrentPrefsOrNull() ?: return@withLock PreferenceWriteResult.Failure(
            key = logicalKey,
            error = null,
            isStorageError = true
        )

        if (currentPrefs[Keys.RECOVERY_KEY_CLEANUP_PENDING] == true) {
            return@withLock PreferenceWriteResult.Failure(
                key = logicalKey,
                error = CryptoError.RecoveryPending
            )
        }

        // Refuse to overwrite an existing undecryptable encrypted value so user data is never lost silently.
        checkExistingNotCorrupted(currentPrefs[prefKey])?.let { error ->
            return@withLock PreferenceWriteResult.Failure(logicalKey, error)
        }

        val allowCreateKey = !hasAnyEncryptedEntry(currentPrefs)
        val encrypted = when (val result = cipher.encrypt(plaintext, allowCreateKey = allowCreateKey)) {
            is EncryptResult.Success -> result.encodedValue
            is EncryptResult.Failure -> return@withLock PreferenceWriteResult.Failure(logicalKey, result.error)
        }

        return@withLock try {
            dataStore.edit { prefs ->
                prefs[prefKey] = encrypted
                val currentRev = prefs[Keys.SENSITIVE_CONFIG_REVISION] ?: 0L
                prefs[Keys.SENSITIVE_CONFIG_REVISION] = currentRev + 1L
            }
            PreferenceWriteResult.Success
        } catch (_: IOException) {
            PreferenceWriteResult.Failure(
                key = logicalKey,
                error = null,
                isStorageError = true
            )
        } catch (_: RuntimeException) {
            PreferenceWriteResult.Failure(
                key = logicalKey,
                error = null,
                isStorageError = true
            )
        }
    }

    private suspend fun readCurrentPrefsOrNull(): Preferences? {
        return try {
            dataStore.data.first()
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun buildSensitiveSnapshot(prefs: Preferences): SensitivePreferencesSnapshot {
        val sendersState = readAndDecode(
            stored = prefs[Keys.BANK_SENDERS],
            logicalKey = SensitivePreferenceKey.BANK_SENDERS,
            defaultValue = emptyList(),
            decoder = { raw -> json.decodeFromString<List<String>>(raw) }
        )
        val patternsState = readAndDecode(
            stored = prefs[Keys.SMS_PATTERNS],
            logicalKey = SensitivePreferenceKey.SMS_PATTERNS,
            defaultValue = DefaultSmsPatterns.allDefaults,
            decoder = { raw ->
                json.decodeFromString<List<SmsPattern>>(raw).ifEmpty { DefaultSmsPatterns.allDefaults }
            }
        )
        val ignoredState = readAndDecode(
            stored = prefs[Keys.IGNORED_TX_IDS],
            logicalKey = SensitivePreferenceKey.IGNORED_TRANSACTION_IDS,
            defaultValue = emptySet(),
            decoder = { raw -> json.decodeFromString<List<Long>>(raw).toSet() }
        )
        val thresholdsState = readAndDecode(
            stored = prefs[Keys.SPENDING_ALERT_THRESHOLDS],
            logicalKey = SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS,
            defaultValue = emptyList(),
            decoder = { raw -> json.decodeFromString<List<Long>>(raw).sorted() }
        )
        val notifiedState = readNotifiedAlertState(prefs)

        return SensitivePreferencesSnapshot(
            bankSenders = sendersState,
            smsPatterns = patternsState,
            ignoredTransactionIds = ignoredState,
            spendingAlertThresholds = thresholdsState,
            notifiedAlertState = notifiedState,
            pendingKeyCleanup = prefs[Keys.RECOVERY_KEY_CLEANUP_PENDING] == true,
            configRevision = prefs[Keys.SENSITIVE_CONFIG_REVISION] ?: 0L,
            spendingAlertsEnabled = prefs[Keys.SPENDING_ALERTS_ENABLED] ?: false
        )
    }

    private fun buildBackgroundAlertSnapshot(prefs: Preferences): BackgroundAlertSnapshotResult {
        val snapshot = buildSensitiveSnapshot(prefs)
        if (snapshot.pendingKeyCleanup) {
            return BackgroundAlertSnapshotResult.Unavailable(
                mapOf(SensitivePreferenceKey.BANK_SENDERS to CryptoError.RecoveryPending)
            )
        }

        val unavailable = linkedMapOf<SensitivePreferenceKey, CryptoError?>()

        val senders = when (val state = snapshot.bankSenders) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[state.key] = state.error
                null
            }
        }
        val patterns = when (val state = snapshot.smsPatterns) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[state.key] = state.error
                null
            }
        }
        val ignoredIds = when (val state = snapshot.ignoredTransactionIds) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[state.key] = state.error
                null
            }
        }
        val thresholds = when (val state = snapshot.spendingAlertThresholds) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[state.key] = state.error
                null
            }
        }
        val notified = when (val state = snapshot.notifiedAlertState) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[state.key] = state.error
                null
            }
        }

        if (unavailable.isNotEmpty() ||
            senders == null ||
            patterns == null ||
            ignoredIds == null ||
            thresholds == null ||
            notified == null
        ) {
            return BackgroundAlertSnapshotResult.Unavailable(unavailable)
        }

        return BackgroundAlertSnapshotResult.Ready(
            BackgroundAlertSnapshot(
                bankSenders = senders,
                smsPatterns = patterns,
                ignoredTransactionIds = ignoredIds,
                usePersianDigits = prefs[Keys.PERSIAN_DIGITS] ?: true,
                alertsEnabled = prefs[Keys.SPENDING_ALERTS_ENABLED] ?: false,
                thresholds = thresholds,
                notifiedState = notified,
                configRevision = snapshot.configRevision
            )
        )
    }

    private fun checkExistingNotCorrupted(existingStored: String?): CryptoError? {
        if (existingStored == null || !cipher.isEncryptedValue(existingStored)) return null
        return when (val decryptResult = cipher.decrypt(existingStored)) {
            is DecryptResult.Success -> null
            is DecryptResult.Failure -> decryptResult.error
        }
    }

    private fun hasAnyEncryptedEntry(prefs: Preferences): Boolean {
        return sensitiveKeySpecs.any { spec -> cipher.isEncryptedValue(prefs[spec.prefKey]) }
    }

    private fun readNotifiedAlertState(prefs: Preferences): PreferenceReadState<NotifiedAlertState> {
        val rawMonthStored = prefs[Keys.NOTIFIED_MONTH_KEY]
        val rawThresholdsStored = prefs[Keys.NOTIFIED_THRESHOLDS]
        val rawOutboxStored = prefs[Keys.ALERT_NOTIFICATION_OUTBOX]

        if (rawMonthStored.isNullOrBlank() && rawThresholdsStored.isNullOrBlank() && rawOutboxStored.isNullOrBlank()) {
            return PreferenceReadState.Missing(NotifiedAlertState())
        }

        val monthState = readRawString(rawMonthStored, SensitivePreferenceKey.NOTIFIED_ALERT_STATE)
        val monthValue = when (monthState) {
            is PreferenceReadState.Loaded -> monthState.value
            is PreferenceReadState.Missing -> monthState.defaultValue
            is PreferenceReadState.Unavailable -> return monthState
        }

        val thresholdsState = readAndDecode(
            stored = rawThresholdsStored,
            logicalKey = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
            defaultValue = emptySet(),
            decoder = { raw -> json.decodeFromString<List<Long>>(raw).toSet() }
        )
        val thresholdsValue = when (thresholdsState) {
            is PreferenceReadState.Loaded -> thresholdsState.value
            is PreferenceReadState.Missing -> thresholdsState.defaultValue
            is PreferenceReadState.Unavailable -> return thresholdsState
        }

        val outboxState = readAndDecode(
            stored = rawOutboxStored,
            logicalKey = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
            defaultValue = emptyList(),
            decoder = { raw -> json.decodeFromString<List<PendingAlertNotification>>(raw) }
        )
        val outboxValue = when (outboxState) {
            is PreferenceReadState.Loaded -> outboxState.value
            is PreferenceReadState.Missing -> outboxState.defaultValue
            is PreferenceReadState.Unavailable -> return outboxState
        }

        val wasLegacy = (monthState as? PreferenceReadState.Loaded)?.wasLegacyPlaintext == true ||
            (thresholdsState as? PreferenceReadState.Loaded)?.wasLegacyPlaintext == true ||
            (outboxState as? PreferenceReadState.Loaded)?.wasLegacyPlaintext == true

        return PreferenceReadState.Loaded(
            value = NotifiedAlertState(
                monthKey = monthValue,
                notifiedThresholds = thresholdsValue,
                pendingOutbox = outboxValue
            ),
            wasLegacyPlaintext = wasLegacy
        )
    }

    private fun readRawString(
        stored: String?,
        logicalKey: SensitivePreferenceKey
    ): PreferenceReadState<String> {
        if (stored == null || stored.isEmpty()) {
            return PreferenceReadState.Missing("")
        }
        return if (cipher.isEncryptedValue(stored)) {
            when (val decrypted = cipher.decrypt(stored)) {
                is DecryptResult.Success -> PreferenceReadState.Loaded(decrypted.plaintext, wasLegacyPlaintext = false)
                is DecryptResult.Failure -> PreferenceReadState.Unavailable(logicalKey, error = decrypted.error)
            }
        } else {
            PreferenceReadState.Loaded(stored, wasLegacyPlaintext = true)
        }
    }

    private fun <T> readAndDecode(
        stored: String?,
        logicalKey: SensitivePreferenceKey,
        defaultValue: T,
        decoder: (String) -> T
    ): PreferenceReadState<T> {
        if (stored == null || stored.isBlank()) {
            return PreferenceReadState.Missing(defaultValue)
        }

        val plaintext: String
        val wasLegacy: Boolean
        if (cipher.isEncryptedValue(stored)) {
            when (val decrypted = cipher.decrypt(stored)) {
                is DecryptResult.Success -> {
                    plaintext = decrypted.plaintext
                    wasLegacy = false
                }
                is DecryptResult.Failure -> {
                    return PreferenceReadState.Unavailable(logicalKey, error = decrypted.error)
                }
            }
        } else {
            plaintext = stored
            wasLegacy = true
        }

        return try {
            PreferenceReadState.Loaded(decoder(plaintext), wasLegacyPlaintext = wasLegacy)
        } catch (_: Exception) {
            PreferenceReadState.Unavailable(
                key = logicalKey,
                error = null,
                isDecodingError = true
            )
        }
    }

    /**
     * Prevents user-pasted real bank SMS messages from being persisted on disk inside custom
     * pattern definitions while preserving synthetic built-in samples.
     */
    private fun sanitizePatternsForStorage(patterns: List<SmsPattern>): List<SmsPattern> {
        val builtInSamples = DefaultSmsPatterns.allDefaults.associate { it.id to it.sampleSms }
        return patterns.map { pattern ->
            val safeSample = if (pattern.isBuiltIn) {
                builtInSamples[pattern.id].orEmpty()
            } else {
                ""
            }
            if (pattern.sampleSms == safeSample) pattern else pattern.copy(sampleSms = safeSample)
        }
    }
}
