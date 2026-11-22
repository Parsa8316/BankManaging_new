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

class PreferencesRepository(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private object Keys {
        val BANK_SENDERS = stringPreferencesKey("bank_senders_json")
        val SMS_PATTERNS = stringPreferencesKey("sms_patterns_json")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val PERSIAN_DIGITS = booleanPreferencesKey("use_persian_digits")
        val IGNORED_TX_IDS = stringPreferencesKey("ignored_transaction_ids_json")
        val SPENDING_ALERTS_ENABLED = booleanPreferencesKey("spending_alerts_enabled")
        val SPENDING_ALERT_THRESHOLDS = stringPreferencesKey("spending_alert_thresholds_json")
        val NOTIFIED_MONTH_KEY = stringPreferencesKey("notified_alert_month_key")
        val NOTIFIED_THRESHOLDS = stringPreferencesKey("notified_alert_thresholds_json")
    }

    val bankSenders: Flow<List<String>> = context.dataStore.data.map { prefs ->
        decodeSenders(prefs[Keys.BANK_SENDERS])
    }

    val smsPatterns: Flow<List<SmsPattern>> = context.dataStore.data.map { prefs ->
        decodePatterns(prefs[Keys.SMS_PATTERNS])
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
        decodeLongSet(prefs[Keys.IGNORED_TX_IDS])
    }

    val spendingAlertsEnabled: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.SPENDING_ALERTS_ENABLED] ?: false
    }

    val spendingAlertThresholds: Flow<List<Long>> = context.dataStore.data.map { prefs ->
        decodeLongList(prefs[Keys.SPENDING_ALERT_THRESHOLDS]).sorted()
    }

    suspend fun getNotifiedAlertState(): NotifiedAlertState {
        val prefs = context.dataStore.data.first()
        return NotifiedAlertState(
            monthKey = prefs[Keys.NOTIFIED_MONTH_KEY].orEmpty(),
            notifiedThresholds = decodeLongSet(prefs[Keys.NOTIFIED_THRESHOLDS])
        )
    }

    suspend fun getBackgroundAlertSnapshot(): BackgroundAlertSnapshot {
        val prefs = context.dataStore.data.first()
        return BackgroundAlertSnapshot(
            bankSenders = decodeSenders(prefs[Keys.BANK_SENDERS]),
            smsPatterns = decodePatterns(prefs[Keys.SMS_PATTERNS]),
            ignoredTransactionIds = decodeLongSet(prefs[Keys.IGNORED_TX_IDS]),
            usePersianDigits = prefs[Keys.PERSIAN_DIGITS] ?: true,
            alertsEnabled = prefs[Keys.SPENDING_ALERTS_ENABLED] ?: false,
            thresholds = decodeLongList(prefs[Keys.SPENDING_ALERT_THRESHOLDS]).sorted(),
            notifiedState = NotifiedAlertState(
                monthKey = prefs[Keys.NOTIFIED_MONTH_KEY].orEmpty(),
                notifiedThresholds = decodeLongSet(prefs[Keys.NOTIFIED_THRESHOLDS])
            )
        )
    }

    suspend fun saveBankSenders(senders: List<String>) {
        context.dataStore.edit { prefs ->
            prefs[Keys.BANK_SENDERS] = json.encodeToString(senders)
        }
    }

    suspend fun saveSmsPatterns(patterns: List<SmsPattern>) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SMS_PATTERNS] = json.encodeToString(patterns)
        }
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
        context.dataStore.edit { prefs ->
            prefs[Keys.IGNORED_TX_IDS] = json.encodeToString(ids.toList())
        }
    }

    suspend fun setSpendingAlertsEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SPENDING_ALERTS_ENABLED] = enabled
        }
    }

    suspend fun saveSpendingAlertThresholds(thresholds: List<Long>) {
        val sortedUnique = thresholds.filter { it > 0L }.distinct().sorted()
        context.dataStore.edit { prefs ->
            prefs[Keys.SPENDING_ALERT_THRESHOLDS] = json.encodeToString(sortedUnique)
        }
    }

    suspend fun saveNotifiedAlertState(monthKey: String, notifiedThresholds: Set<Long>) {
        context.dataStore.edit { prefs ->
            prefs[Keys.NOTIFIED_MONTH_KEY] = monthKey
            prefs[Keys.NOTIFIED_THRESHOLDS] = json.encodeToString(notifiedThresholds.toList())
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
