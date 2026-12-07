package com.bankmanaging.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.bankmanaging.app.model.DefaultSmsPatterns
import com.bankmanaging.app.model.SmsPattern
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import java.io.IOException

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "bank_managing_prefs")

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

    val valueOrNull: T?
        get() = when (this) {
            is Loaded -> value
            is Missing -> defaultValue
            is Unavailable -> null
        }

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

sealed interface MigrationResult {
    data object NotNeeded : MigrationResult
    data class Migrated(val migratedCount: Int) : MigrationResult
    data class Failed(
        val failedKeys: Map<SensitivePreferenceKey, CryptoError>,
        val preservedPlaintextCount: Int,
        val isStorageError: Boolean = false
    ) : MigrationResult
}

data class NotifiedAlertState(
    val monthKey: String = "",
    val notifiedThresholds: Set<Long> = emptySet()
)

data class BackgroundAlertSnapshot(
    val bankSenders: List<String>,
    val smsPatterns: List<SmsPattern>,
    val ignoredTransactionIds: Set<Long>,
    val usePersianDigits: Boolean,
    val alertsEnabled: Boolean,
    val thresholds: List<Long>,
    val notifiedState: NotifiedAlertState
)

sealed interface BackgroundAlertSnapshotResult {
    data class Ready(val snapshot: BackgroundAlertSnapshot) : BackgroundAlertSnapshotResult
    data class Unavailable(val unavailableKeys: Map<SensitivePreferenceKey, CryptoError?>) : BackgroundAlertSnapshotResult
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
 * - Missing preferences are always distinguished from decryption or decoding failures.
 * - Unreadable encrypted values are never silently overwritten, deleted, or replaced with defaults.
 * - Save operations fail explicitly if encryption fails and never fall back to plaintext writes.
 * - Legacy plaintext migration is atomic: if any key fails to encrypt, original values remain intact.
 */
class PreferencesRepository(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SensitiveDataCipher = KeystoreCrypto
) {

    constructor(
        context: Context,
        cipher: SensitiveDataCipher = KeystoreCrypto
    ) : this(context.dataStore, cipher)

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
        SensitiveKeySpec(Keys.NOTIFIED_THRESHOLDS, SensitivePreferenceKey.NOTIFIED_ALERT_STATE)
    )

    val bankSendersState: Flow<PreferenceReadState<List<String>>> = dataStore.data.map { prefs ->
        readAndDecode(
            stored = prefs[Keys.BANK_SENDERS],
            logicalKey = SensitivePreferenceKey.BANK_SENDERS,
            defaultValue = emptyList(),
            decoder = { raw -> json.decodeFromString<List<String>>(raw) }
        )
    }

    val smsPatternsState: Flow<PreferenceReadState<List<SmsPattern>>> = dataStore.data.map { prefs ->
        readAndDecode(
            stored = prefs[Keys.SMS_PATTERNS],
            logicalKey = SensitivePreferenceKey.SMS_PATTERNS,
            defaultValue = DefaultSmsPatterns.allDefaults,
            decoder = { raw ->
                json.decodeFromString<List<SmsPattern>>(raw).ifEmpty { DefaultSmsPatterns.allDefaults }
            }
        )
    }

    val ignoredTransactionIdsState: Flow<PreferenceReadState<Set<Long>>> = dataStore.data.map { prefs ->
        readAndDecode(
            stored = prefs[Keys.IGNORED_TX_IDS],
            logicalKey = SensitivePreferenceKey.IGNORED_TRANSACTION_IDS,
            defaultValue = emptySet(),
            decoder = { raw -> json.decodeFromString<List<Long>>(raw).toSet() }
        )
    }

    val spendingAlertThresholdsState: Flow<PreferenceReadState<List<Long>>> = dataStore.data.map { prefs ->
        readAndDecode(
            stored = prefs[Keys.SPENDING_ALERT_THRESHOLDS],
            logicalKey = SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS,
            defaultValue = emptyList(),
            decoder = { raw -> json.decodeFromString<List<Long>>(raw).sorted() }
        )
    }

    val themeMode: Flow<ThemeMode> = dataStore.data.map { prefs ->
        when (prefs[Keys.THEME_MODE]) {
            ThemeMode.LIGHT.name -> ThemeMode.LIGHT
            ThemeMode.DARK.name -> ThemeMode.DARK
            else -> ThemeMode.SYSTEM
        }
    }

    val usePersianDigits: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[Keys.PERSIAN_DIGITS] ?: true
    }

    val spendingAlertsEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[Keys.SPENDING_ALERTS_ENABLED] ?: false
    }

    /**
     * Atomically migrates any legacy plaintext sensitive values in DataStore to AES-256-GCM
     * encrypted format without losing existing user data.
     *
     * - Already encrypted values (starting with "enc:") are never re-encrypted or modified.
     * - Failed decryptions are never misclassified as legacy plaintext.
     * - All legacy values are encrypted in memory first; if any encryption fails, DataStore is
     *   not edited and every original plaintext value is preserved untouched.
     */
    suspend fun migrateLegacySensitivePrefsIfNeeded(): MigrationResult {
        val currentPrefs = try {
            dataStore.data.first()
        } catch (_: IOException) {
            return MigrationResult.Failed(
                failedKeys = emptyMap(),
                preservedPlaintextCount = 0,
                isStorageError = true
            )
        }

        val candidates = mutableListOf<Triple<SensitiveKeySpec, String, String>>()
        for (spec in sensitiveKeySpecs) {
            val existing = currentPrefs[spec.prefKey] ?: continue
            if (existing.isBlank() || cipher.isEncryptedValue(existing)) continue

            val payloadToEncrypt = if (spec.prefKey == Keys.SMS_PATTERNS) {
                val parsed = runCatching { json.decodeFromString<List<SmsPattern>>(existing) }.getOrNull()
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
            return MigrationResult.NotNeeded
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
            return MigrationResult.Failed(
                failedKeys = failedKeys,
                preservedPlaintextCount = candidates.size
            )
        }

        return try {
            var appliedCount = 0
            dataStore.edit { mutablePrefs ->
                for ((prefKey, pair) in encryptedByKey) {
                    val (expectedOriginal, encryptedValue) = pair
                    if (mutablePrefs[prefKey] == expectedOriginal) {
                        mutablePrefs[prefKey] = encryptedValue
                        appliedCount++
                    }
                }
            }
            if (appliedCount == 0) MigrationResult.NotNeeded else MigrationResult.Migrated(appliedCount)
        } catch (_: IOException) {
            MigrationResult.Failed(
                failedKeys = emptyMap(),
                preservedPlaintextCount = candidates.size,
                isStorageError = true
            )
        }
    }

    suspend fun getNotifiedAlertState(): PreferenceReadState<NotifiedAlertState> {
        val prefs = try {
            dataStore.data.first()
        } catch (_: IOException) {
            return PreferenceReadState.Unavailable(
                key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                error = null,
                isDecodingError = false
            )
        }
        return readNotifiedAlertState(prefs)
    }

    suspend fun getBackgroundAlertSnapshot(): BackgroundAlertSnapshotResult {
        val prefs = try {
            dataStore.data.first()
        } catch (_: IOException) {
            return BackgroundAlertSnapshotResult.Unavailable(
                mapOf(SensitivePreferenceKey.BANK_SENDERS to null)
            )
        }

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

        val unavailable = linkedMapOf<SensitivePreferenceKey, CryptoError?>()
        listOf(sendersState, patternsState, ignoredState, thresholdsState, notifiedState).forEach { state ->
            if (state is PreferenceReadState.Unavailable) {
                unavailable[state.key] = state.error
            }
        }
        if (unavailable.isNotEmpty()) {
            return BackgroundAlertSnapshotResult.Unavailable(unavailable)
        }

        return BackgroundAlertSnapshotResult.Ready(
            BackgroundAlertSnapshot(
                bankSenders = sendersState.valueOrNull ?: emptyList(),
                smsPatterns = patternsState.valueOrNull ?: DefaultSmsPatterns.allDefaults,
                ignoredTransactionIds = ignoredState.valueOrNull ?: emptySet(),
                usePersianDigits = prefs[Keys.PERSIAN_DIGITS] ?: true,
                alertsEnabled = prefs[Keys.SPENDING_ALERTS_ENABLED] ?: false,
                thresholds = thresholdsState.valueOrNull ?: emptyList(),
                notifiedState = notifiedState.valueOrNull ?: NotifiedAlertState()
            )
        )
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

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = mode.name
        }
    }

    suspend fun setUsePersianDigits(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.PERSIAN_DIGITS] = enabled
        }
    }

    suspend fun saveIgnoredTransactionIds(ids: Set<Long>): PreferenceWriteResult {
        return writeSensitive(
            prefKey = Keys.IGNORED_TX_IDS,
            logicalKey = SensitivePreferenceKey.IGNORED_TRANSACTION_IDS,
            plaintext = json.encodeToString(ids.toList())
        )
    }

    suspend fun setSpendingAlertsEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.SPENDING_ALERTS_ENABLED] = enabled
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
        notifiedThresholds: Set<Long>
    ): PreferenceWriteResult {
        val currentPrefs = try {
            dataStore.data.first()
        } catch (_: IOException) {
            return PreferenceWriteResult.Failure(
                key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                error = null,
                isStorageError = true
            )
        }

        // Preserve undecryptable ciphertext rather than overwriting it silently.
        checkExistingNotCorrupted(currentPrefs[Keys.NOTIFIED_MONTH_KEY])?.let { error ->
            return PreferenceWriteResult.Failure(SensitivePreferenceKey.NOTIFIED_ALERT_STATE, error)
        }
        checkExistingNotCorrupted(currentPrefs[Keys.NOTIFIED_THRESHOLDS])?.let { error ->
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

        return try {
            dataStore.edit { prefs ->
                prefs[Keys.NOTIFIED_MONTH_KEY] = encMonth
                prefs[Keys.NOTIFIED_THRESHOLDS] = encThresholds
            }
            PreferenceWriteResult.Success
        } catch (_: IOException) {
            PreferenceWriteResult.Failure(
                key = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
                error = null,
                isStorageError = true
            )
        }
    }

    /**
     * Controlled recovery operation triggered ONLY by an explicit user confirmation when
     * encrypted preferences cannot be decrypted (e.g. missing/invalidated Keystore key).
     *
     * Deletes the unavailable Keystore key alias and clears encrypted sensitive entries so
     * fresh encrypted settings can be saved, while preserving ordinary UI settings.
     */
    suspend fun resetUnrecoverableSensitivePreferences(): KeyResetResult {
        val resetKeyResult = cipher.resetKey()
        if (resetKeyResult is KeyResetResult.Failure) {
            return resetKeyResult
        }
        return try {
            dataStore.edit { prefs ->
                for (spec in sensitiveKeySpecs) {
                    prefs.remove(spec.prefKey)
                }
            }
            KeyResetResult.Success
        } catch (_: IOException) {
            KeyResetResult.Failure(CryptoError.GeneralFailure)
        }
    }

    private suspend fun writeSensitive(
        prefKey: Preferences.Key<String>,
        logicalKey: SensitivePreferenceKey,
        plaintext: String
    ): PreferenceWriteResult {
        val currentPrefs = try {
            dataStore.data.first()
        } catch (_: IOException) {
            return PreferenceWriteResult.Failure(
                key = logicalKey,
                error = null,
                isStorageError = true
            )
        }

        // Refuse to overwrite an existing undecryptable encrypted value so user data is never lost silently.
        checkExistingNotCorrupted(currentPrefs[prefKey])?.let { error ->
            return PreferenceWriteResult.Failure(logicalKey, error)
        }

        val allowCreateKey = !hasAnyEncryptedEntry(currentPrefs)
        val encrypted = when (val result = cipher.encrypt(plaintext, allowCreateKey = allowCreateKey)) {
            is EncryptResult.Success -> result.encodedValue
            is EncryptResult.Failure -> return PreferenceWriteResult.Failure(logicalKey, result.error)
        }

        return try {
            dataStore.edit { prefs ->
                prefs[prefKey] = encrypted
            }
            PreferenceWriteResult.Success
        } catch (_: IOException) {
            PreferenceWriteResult.Failure(
                key = logicalKey,
                error = null,
                isStorageError = true
            )
        }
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

        if (rawMonthStored.isNullOrBlank() && rawThresholdsStored.isNullOrBlank()) {
            return PreferenceReadState.Missing(NotifiedAlertState())
        }

        val monthState = readRawString(rawMonthStored, SensitivePreferenceKey.NOTIFIED_ALERT_STATE)
        if (monthState is PreferenceReadState.Unavailable) return monthState

        val thresholdsState = readAndDecode(
            stored = rawThresholdsStored,
            logicalKey = SensitivePreferenceKey.NOTIFIED_ALERT_STATE,
            defaultValue = emptySet(),
            decoder = { raw -> json.decodeFromString<List<Long>>(raw).toSet() }
        )
        if (thresholdsState is PreferenceReadState.Unavailable) return thresholdsState

        val wasLegacy = (monthState as? PreferenceReadState.Loaded)?.wasLegacyPlaintext == true ||
            (thresholdsState as? PreferenceReadState.Loaded)?.wasLegacyPlaintext == true

        return PreferenceReadState.Loaded(
            value = NotifiedAlertState(
                monthKey = monthState.valueOrNull.orEmpty(),
                notifiedThresholds = thresholdsState.valueOrNull ?: emptySet()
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
