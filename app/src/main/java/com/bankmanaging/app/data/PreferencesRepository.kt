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

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "bank_managing_prefs")

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK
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

/**
 * Persists user preferences in Android DataStore.
 *
 * Ordinary UI settings (theme mode, Persian digits toggle, alert switch) are stored directly
 * in DataStore Preferences. Financial-privacy preferences (bank senders, custom SMS patterns,
 * ignored transaction IDs, spending alert thresholds, and triggered alert history) are encrypted
 * at rest with Android Keystore AES-256-GCM via [KeystoreCrypto], with transparent migration
 * from legacy unencrypted values.
 */
class PreferencesRepository(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private object Keys {
        // Sensitive financial-privacy keys (encrypted at rest via KeystoreCrypto)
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

    private val sensitiveKeys = listOf(
        Keys.BANK_SENDERS,
        Keys.SMS_PATTERNS,
        Keys.IGNORED_TX_IDS,
        Keys.SPENDING_ALERT_THRESHOLDS,
        Keys.NOTIFIED_MONTH_KEY,
        Keys.NOTIFIED_THRESHOLDS
    )

    val bankSenders: Flow<List<String>> = context.dataStore.data.map { prefs ->
        decodeSenders(readSensitive(prefs[Keys.BANK_SENDERS]))
    }

    val smsPatterns: Flow<List<SmsPattern>> = context.dataStore.data.map { prefs ->
        decodePatterns(readSensitive(prefs[Keys.SMS_PATTERNS]))
    }

    val themeMode: Flow<ThemeMode> = context.dataStore.data.map { prefs ->
        when (prefs[Keys.THEME_MODE]) {
            ThemeMode.LIGHT.name -> ThemeMode.LIGHT
            ThemeMode.DARK.name -> ThemeMode.DARK
            else -> ThemeMode.SYSTEM
        }
    }

    val usePersianDigits: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.PERSIAN_DIGITS] ?: true
    }

    val ignoredTransactionIds: Flow<Set<Long>> = context.dataStore.data.map { prefs ->
        decodeLongSet(readSensitive(prefs[Keys.IGNORED_TX_IDS]))
    }

    val spendingAlertsEnabled: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.SPENDING_ALERTS_ENABLED] ?: false
    }

    val spendingAlertThresholds: Flow<List<Long>> = context.dataStore.data.map { prefs ->
        decodeLongList(readSensitive(prefs[Keys.SPENDING_ALERT_THRESHOLDS])).sorted()
    }

    /**
     * Safely migrates any legacy plaintext sensitive values in DataStore to AES-256-GCM
     * Keystore-encrypted format without losing existing user data.
     * Also scrubs any user-pasted raw SMS text from saved custom pattern definitions.
     */
    suspend fun migrateLegacySensitivePrefsIfNeeded() {
        runCatching {
            context.dataStore.edit { prefs ->
                for (key in sensitiveKeys) {
                    val existing = prefs[key] ?: continue
                    if (existing.isBlank() || KeystoreCrypto.isEncryptedValue(existing)) continue

                    val payloadToEncrypt = if (key == Keys.SMS_PATTERNS) {
                        val sanitized = sanitizePatternsForStorage(decodePatterns(existing))
                        json.encodeToString(sanitized)
                    } else {
                        existing
                    }
                    val encrypted = KeystoreCrypto.encrypt(payloadToEncrypt)
                    if (encrypted != null) {
                        prefs[key] = encrypted
                    }
                }
            }
        }
    }

    suspend fun getNotifiedAlertState(): NotifiedAlertState {
        val prefs = context.dataStore.data.first()
        return NotifiedAlertState(
            monthKey = readSensitive(prefs[Keys.NOTIFIED_MONTH_KEY]).orEmpty(),
            notifiedThresholds = decodeLongSet(readSensitive(prefs[Keys.NOTIFIED_THRESHOLDS]))
        )
    }

    suspend fun getBackgroundAlertSnapshot(): BackgroundAlertSnapshot {
        val prefs = context.dataStore.data.first()
        return BackgroundAlertSnapshot(
            bankSenders = decodeSenders(readSensitive(prefs[Keys.BANK_SENDERS])),
            smsPatterns = decodePatterns(readSensitive(prefs[Keys.SMS_PATTERNS])),
            ignoredTransactionIds = decodeLongSet(readSensitive(prefs[Keys.IGNORED_TX_IDS])),
            usePersianDigits = prefs[Keys.PERSIAN_DIGITS] ?: true,
            alertsEnabled = prefs[Keys.SPENDING_ALERTS_ENABLED] ?: false,
            thresholds = decodeLongList(readSensitive(prefs[Keys.SPENDING_ALERT_THRESHOLDS])).sorted(),
            notifiedState = NotifiedAlertState(
                monthKey = readSensitive(prefs[Keys.NOTIFIED_MONTH_KEY]).orEmpty(),
                notifiedThresholds = decodeLongSet(readSensitive(prefs[Keys.NOTIFIED_THRESHOLDS]))
            )
        )
    }

    suspend fun saveBankSenders(senders: List<String>) {
        writeSensitive(Keys.BANK_SENDERS, json.encodeToString(senders))
    }

    suspend fun saveSmsPatterns(patterns: List<SmsPattern>) {
        val sanitized = sanitizePatternsForStorage(patterns)
        writeSensitive(Keys.SMS_PATTERNS, json.encodeToString(sanitized))
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.dataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = mode.name
        }
    }

    suspend fun setUsePersianDigits(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.PERSIAN_DIGITS] = enabled
        }
    }

    suspend fun saveIgnoredTransactionIds(ids: Set<Long>) {
        writeSensitive(Keys.IGNORED_TX_IDS, json.encodeToString(ids.toList()))
    }

    suspend fun setSpendingAlertsEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SPENDING_ALERTS_ENABLED] = enabled
        }
    }

    suspend fun saveSpendingAlertThresholds(thresholds: List<Long>) {
        val sortedUnique = thresholds.filter { it > 0L }.distinct().sorted()
        writeSensitive(Keys.SPENDING_ALERT_THRESHOLDS, json.encodeToString(sortedUnique))
    }

    suspend fun saveNotifiedAlertState(monthKey: String, notifiedThresholds: Set<Long>) {
        val encMonth = KeystoreCrypto.encrypt(monthKey) ?: return
        val encThresholds = KeystoreCrypto.encrypt(json.encodeToString(notifiedThresholds.toList())) ?: return
        context.dataStore.edit { prefs ->
            prefs[Keys.NOTIFIED_MONTH_KEY] = encMonth
            prefs[Keys.NOTIFIED_THRESHOLDS] = encThresholds
        }
    }

    private suspend fun writeSensitive(key: Preferences.Key<String>, plaintext: String) {
        val encrypted = KeystoreCrypto.encrypt(plaintext) ?: return
        context.dataStore.edit { prefs ->
            prefs[key] = encrypted
        }
    }

    /**
     * Reads a sensitive preference value. Supports both encrypted ("enc:v1:...") values and
     * legacy plaintext values so pre-existing user preferences continue working seamlessly.
     */
    private fun readSensitive(stored: String?): String? {
        if (stored.isNullOrBlank()) return null
        return if (KeystoreCrypto.isEncryptedValue(stored)) {
            KeystoreCrypto.decrypt(stored)
        } else {
            stored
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

    private fun decodeSenders(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
    }

    private fun decodePatterns(raw: String?): List<SmsPattern> {
        if (raw.isNullOrBlank()) return DefaultSmsPatterns.allDefaults
        return runCatching { json.decodeFromString<List<SmsPattern>>(raw) }
            .getOrDefault(DefaultSmsPatterns.allDefaults)
            .ifEmpty { DefaultSmsPatterns.allDefaults }
    }

    private fun decodeLongSet(raw: String?): Set<Long> {
        if (raw.isNullOrBlank()) return emptySet()
        return runCatching { json.decodeFromString<List<Long>>(raw).toSet() }.getOrDefault(emptySet())
    }

    private fun decodeLongList(raw: String?): List<Long> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<Long>>(raw) }.getOrDefault(emptyList())
    }
}
