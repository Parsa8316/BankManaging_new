package com.bankmanaging.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bankmanaging.app.R
import com.bankmanaging.app.data.CryptoError
import com.bankmanaging.app.data.KeyResetResult
import com.bankmanaging.app.data.MigrationResult
import com.bankmanaging.app.data.PreferenceReadState
import com.bankmanaging.app.data.PreferenceWriteResult
import com.bankmanaging.app.data.PreferencesRepository
import com.bankmanaging.app.data.SensitivePreferenceKey
import com.bankmanaging.app.data.SmsParser
import com.bankmanaging.app.data.SmsRepository
import com.bankmanaging.app.data.SpendingAlertNotifier
import com.bankmanaging.app.data.ThemeMode
import com.bankmanaging.app.model.BankTransaction
import com.bankmanaging.app.model.DefaultSmsPatterns
import com.bankmanaging.app.model.PersianDate
import com.bankmanaging.app.model.SmsPattern
import com.bankmanaging.app.model.TransactionFilter
import com.bankmanaging.app.model.TransactionKind
import com.bankmanaging.app.ui.util.Formatters
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class ExpenseCategorySlice(
    val category: String,
    val amountToman: Long,
    val count: Int,
    val percentage: Float
)

data class SensitiveStorageStatus(
    val unavailableKeys: Set<SensitivePreferenceKey> = emptySet(),
    val hasKeyUnavailableError: Boolean = false,
    val migrationFailed: Boolean = false
) {
    val hasAnyIssue: Boolean
        get() = unavailableKeys.isNotEmpty() || migrationFailed

    val canOfferControlledReset: Boolean
        get() = unavailableKeys.isNotEmpty()
}

data class BankUiState(
    val hasSmsPermission: Boolean = false,
    val isLoading: Boolean = false,
    val allTransactions: List<BankTransaction> = emptyList(),
    val filteredTransactions: List<BankTransaction> = emptyList(),
    val ignoredTransactionIds: Set<Long> = emptySet(),
    val ignoredCountInFiltered: Int = 0,
    val totalIncome: Long = 0L,
    val totalOutcome: Long = 0L,
    val netFlow: Long = 0L,
    val latestBalance: Long? = null,
    val currentMonthOutcome: Long = 0L,
    val expenseBreakdown: List<ExpenseCategorySlice> = emptyList(),
    val availableBanks: List<String> = emptyList(),
    val availableTypes: List<String> = emptyList(),
    val filter: TransactionFilter = TransactionFilter.currentMonthDefault(),
    val bankSenders: List<String> = emptyList(),
    val smsPatterns: List<SmsPattern> = DefaultSmsPatterns.allDefaults,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val usePersianDigits: Boolean = true,
    val spendingAlertsEnabled: Boolean = false,
    val spendingAlertThresholds: List<Long> = emptyList(),
    val storageStatus: SensitiveStorageStatus = SensitiveStorageStatus(),
    val snackbarMessage: String? = null
)

class BankViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val smsRepository = SmsRepository(appContext)
    private val prefsRepository = PreferencesRepository(appContext)

    private val _uiState = MutableStateFlow(
        BankUiState(
            hasSmsPermission = smsRepository.hasSmsPermission(),
            filter = TransactionFilter.currentMonthDefault()
        )
    )
    val uiState: StateFlow<BankUiState> = _uiState.asStateFlow()

    // Track per-flow unavailable errors and last surfaced snackbar signature to avoid spam
    private val sourceUnavailableErrors = MutableStateFlow<Map<SensitivePreferenceKey, CryptoError?>>(emptyMap())
    private val uiPrefsUnavailableErrors = MutableStateFlow<Map<SensitivePreferenceKey, CryptoError?>>(emptyMap())
    private val migrationFailedFlag = MutableStateFlow(false)
    private var lastReportedStorageIssueKey: String? = null

    init {
        SpendingAlertNotifier.ensureChannel(appContext)

        // Safely migrate any pre-existing plaintext sensitive prefs to Keystore-encrypted form
        viewModelScope.launch {
            runLegacyMigration()
        }

        // Consolidate sensitive storage status without repeating identical snackbars
        viewModelScope.launch {
            combine(
                sourceUnavailableErrors,
                uiPrefsUnavailableErrors,
                migrationFailedFlag
            ) { srcErr, uiErr, migFailed ->
                val merged = LinkedHashMap<SensitivePreferenceKey, CryptoError?>()
                merged.putAll(srcErr)
                merged.putAll(uiErr)
                SensitiveStorageStatus(
                    unavailableKeys = merged.keys.toSet(),
                    hasKeyUnavailableError = merged.values.any { it?.isKeyUnavailable == true },
                    migrationFailed = migFailed
                )
            }.collect { status ->
                _uiState.update { it.copy(storageStatus = status) }
                val signature = "${status.unavailableKeys.sortedBy { it.ordinal }}|${status.hasKeyUnavailableError}|${status.migrationFailed}"
                if (!status.hasAnyIssue) {
                    lastReportedStorageIssueKey = null
                } else if (signature != lastReportedStorageIssueKey) {
                    lastReportedStorageIssueKey = signature
                    val message = when {
                        status.hasKeyUnavailableError -> appContext.getString(R.string.storage_error_key_unavailable_body)
                        status.unavailableKeys.isNotEmpty() -> appContext.getString(R.string.storage_error_unavailable_body)
                        else -> appContext.getString(R.string.storage_error_migration_body)
                    }
                    showSnackbar(message)
                }
            }
        }

        // Observe SMS source preferences (senders & patterns) -> re-read SMS inbox
        viewModelScope.launch {
            combine(
                prefsRepository.bankSendersState,
                prefsRepository.smsPatternsState
            ) { sendersState, patternsState ->
                sendersState to patternsState
            }.collect { (sendersState, patternsState) ->
                val errors = linkedMapOf<SensitivePreferenceKey, CryptoError?>()
                if (sendersState is PreferenceReadState.Unavailable) {
                    errors[sendersState.key] = sendersState.error
                }
                if (patternsState is PreferenceReadState.Unavailable) {
                    errors[patternsState.key] = patternsState.error
                }
                sourceUnavailableErrors.value = errors

                val effectiveSenders = sendersState.valueOrNull ?: emptyList()
                val effectivePatterns = patternsState.valueOrNull ?: DefaultSmsPatterns.allDefaults

                _uiState.update { current ->
                    current.copy(
                        bankSenders = effectiveSenders,
                        smsPatterns = effectivePatterns
                    )
                }
                if (sendersState !is PreferenceReadState.Unavailable) {
                    refreshTransactions(effectiveSenders, effectivePatterns)
                } else {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            allTransactions = emptyList(),
                            filteredTransactions = emptyList()
                        )
                    }
                }
            }
        }

        // Observe display, ignore list, and alert preferences -> instant recalculation
        viewModelScope.launch {
            combine(
                prefsRepository.themeMode,
                prefsRepository.usePersianDigits,
                prefsRepository.ignoredTransactionIdsState,
                prefsRepository.spendingAlertsEnabled,
                prefsRepository.spendingAlertThresholdsState
            ) { themeMode, persianDigits, ignoredIdsState, alertsEnabled, thresholdsState ->
                UiPrefsSnapshot(
                    themeMode = themeMode,
                    persianDigits = persianDigits,
                    ignoredIdsState = ignoredIdsState,
                    alertsEnabled = alertsEnabled,
                    thresholdsState = thresholdsState
                )
            }.collect { snap ->
                val errors = linkedMapOf<SensitivePreferenceKey, CryptoError?>()
                if (snap.ignoredIdsState is PreferenceReadState.Unavailable) {
                    errors[snap.ignoredIdsState.key] = snap.ignoredIdsState.error
                }
                if (snap.thresholdsState is PreferenceReadState.Unavailable) {
                    errors[snap.thresholdsState.key] = snap.thresholdsState.error
                }
                uiPrefsUnavailableErrors.value = errors

                val effectiveIgnored = snap.ignoredIdsState.valueOrNull ?: emptySet()
                val effectiveThresholds = snap.thresholdsState.valueOrNull ?: emptyList()

                _uiState.update { current ->
                    current.copy(
                        themeMode = snap.themeMode,
                        usePersianDigits = snap.persianDigits,
                        ignoredTransactionIds = effectiveIgnored,
                        spendingAlertsEnabled = snap.alertsEnabled,
                        spendingAlertThresholds = effectiveThresholds
                    )
                }
                val state = _uiState.value
                applyTransactionsAndFilter(
                    all = state.allTransactions,
                    filter = state.filter,
                    ignoredIds = effectiveIgnored
                )
                if (snap.thresholdsState !is PreferenceReadState.Unavailable &&
                    snap.ignoredIdsState !is PreferenceReadState.Unavailable
                ) {
                    evaluateSpendingAlertsIfNeeded()
                }
            }
        }
    }

    private data class UiPrefsSnapshot(
        val themeMode: ThemeMode,
        val persianDigits: Boolean,
        val ignoredIdsState: PreferenceReadState<Set<Long>>,
        val alertsEnabled: Boolean,
        val thresholdsState: PreferenceReadState<List<Long>>
    )

    private suspend fun runLegacyMigration() {
        when (prefsRepository.migrateLegacySensitivePrefsIfNeeded()) {
            is MigrationResult.NotNeeded,
            is MigrationResult.Migrated -> {
                migrationFailedFlag.value = false
            }
            is MigrationResult.Failed -> {
                migrationFailedFlag.value = true
            }
        }
    }

    fun retrySensitiveStorageRecovery() {
        lastReportedStorageIssueKey = null
        viewModelScope.launch {
            runLegacyMigration()
            // Re-evaluate notified state and refresh transactions if senders are readable
            val state = _uiState.value
            if (SensitivePreferenceKey.BANK_SENDERS !in state.storageStatus.unavailableKeys) {
                refreshTransactions()
            }
        }
    }

    fun resetUnrecoverableSensitivePreferences() {
        viewModelScope.launch {
            when (prefsRepository.resetUnrecoverableSensitivePreferences()) {
                is KeyResetResult.Success -> {
                    migrationFailedFlag.value = false
                    lastReportedStorageIssueKey = null
                    showSnackbar(appContext.getString(R.string.storage_reset_success))
                }
                is KeyResetResult.Failure -> {
                    showSnackbar(appContext.getString(R.string.storage_reset_failed))
                }
            }
        }
    }

    fun onPermissionResult(granted: Boolean) {
        _uiState.update { it.copy(hasSmsPermission = granted) }
        if (granted && SensitivePreferenceKey.BANK_SENDERS !in _uiState.value.storageStatus.unavailableKeys) {
            refreshTransactions()
        }
    }

    fun refreshTransactions(
        sendersOverride: List<String>? = null,
        patternsOverride: List<SmsPattern>? = null
    ) {
        if (SensitivePreferenceKey.BANK_SENDERS in _uiState.value.storageStatus.unavailableKeys) {
            _uiState.update { it.copy(isLoading = false) }
            return
        }
        val hasPerm = smsRepository.hasSmsPermission()
        _uiState.update { it.copy(hasSmsPermission = hasPerm, isLoading = true) }
        if (!hasPerm) {
            _uiState.update { it.copy(isLoading = false) }
            return
        }

        val currentState = _uiState.value
        val senders = sendersOverride ?: currentState.bankSenders
        val patterns = patternsOverride ?: currentState.smsPatterns

        viewModelScope.launch {
            val transactions = smsRepository.readBankTransactions(senders, patterns)
            val latest = _uiState.value
            applyTransactionsAndFilter(transactions, latest.filter, latest.ignoredTransactionIds)
            evaluateSpendingAlertsIfNeeded()
        }
    }

    fun updateFilter(newFilter: TransactionFilter) {
        val state = _uiState.value
        applyTransactionsAndFilter(state.allTransactions, newFilter, state.ignoredTransactionIds)
    }

    fun updateSearchQuery(query: String) {
        val state = _uiState.value
        val updated = state.filter.copy(searchQuery = query)
        applyTransactionsAndFilter(state.allTransactions, updated, state.ignoredTransactionIds)
    }

    fun selectCurrentMonth() {
        val (start, end) = PersianDate.currentMonthRange()
        val state = _uiState.value
        val updated = state.filter.copy(fromDate = start, toDate = end)
        applyTransactionsAndFilter(state.allTransactions, updated, state.ignoredTransactionIds)
    }

    fun selectPreviousMonth() {
        val (start, end) = PersianDate.previousMonthRange()
        val state = _uiState.value
        val updated = state.filter.copy(fromDate = start, toDate = end)
        applyTransactionsAndFilter(state.allTransactions, updated, state.ignoredTransactionIds)
    }

    fun selectAllMonths() {
        val state = _uiState.value
        val updated = state.filter.copy(fromDate = null, toDate = null)
        applyTransactionsAndFilter(state.allTransactions, updated, state.ignoredTransactionIds)
    }

    fun resetFilter() {
        val state = _uiState.value
        applyTransactionsAndFilter(state.allTransactions, TransactionFilter(), state.ignoredTransactionIds)
    }

    fun toggleIgnoreTransaction(transactionId: Long) {
        if (SensitivePreferenceKey.IGNORED_TRANSACTION_IDS in _uiState.value.storageStatus.unavailableKeys) {
            showSaveFailureSnackbar()
            return
        }
        val currentIgnored = _uiState.value.ignoredTransactionIds
        val nowIgnored = transactionId !in currentIgnored
        val updated = if (nowIgnored) {
            currentIgnored + transactionId
        } else {
            currentIgnored - transactionId
        }
        viewModelScope.launch {
            when (prefsRepository.saveIgnoredTransactionIds(updated)) {
                is PreferenceWriteResult.Success -> {
                    val msg = appContext.getString(
                        if (nowIgnored) R.string.tx_ignored_snackbar else R.string.tx_restored_snackbar
                    )
                    showSnackbar(msg)
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar()
                }
            }
        }
    }

    private fun applyTransactionsAndFilter(
        all: List<BankTransaction>,
        filter: TransactionFilter,
        ignoredIds: Set<Long>
    ) {
        val filtered = filterTransactions(all, filter)
        var sumIncome = 0L
        var sumOutcome = 0L
        var ignoredInFiltered = 0

        for (tx in filtered) {
            if (tx.id in ignoredIds) {
                ignoredInFiltered++
                continue
            }
            when (tx.kind) {
                TransactionKind.INCOME -> sumIncome = SmsParser.safeAdd(sumIncome, tx.amountToman)
                TransactionKind.OUTCOME -> sumOutcome = SmsParser.safeAdd(sumOutcome, tx.amountToman)
                TransactionKind.OTHER -> Unit
            }
        }

        val latestBalance = filtered
            .firstOrNull { it.id !in ignoredIds && it.balanceToman != null }
            ?.balanceToman

        val (monthStart, monthEnd) = PersianDate.currentMonthRange()
        var currentMonthOutcome = 0L
        for (tx in all) {
            if (tx.id in ignoredIds) continue
            if (tx.kind != TransactionKind.OUTCOME) continue
            if (tx.persianDate < monthStart || tx.persianDate > monthEnd) continue
            currentMonthOutcome = SmsParser.safeAdd(currentMonthOutcome, tx.amountToman)
        }

        val banks = all.map { it.bankName }.filter { it.isNotBlank() }.distinct().sorted()
        val types = all.map { it.type }.filter { it.isNotBlank() }.distinct().sorted()
        val expenseBreakdown = computeExpenseBreakdown(filtered, ignoredIds, sumOutcome)

        _uiState.update {
            it.copy(
                isLoading = false,
                allTransactions = all,
                filteredTransactions = filtered,
                ignoredCountInFiltered = ignoredInFiltered,
                totalIncome = sumIncome,
                totalOutcome = sumOutcome,
                netFlow = sumIncome - sumOutcome,
                latestBalance = latestBalance,
                currentMonthOutcome = currentMonthOutcome,
                expenseBreakdown = expenseBreakdown,
                availableBanks = banks,
                availableTypes = types,
                filter = filter
            )
        }
    }

    private fun computeExpenseBreakdown(
        filtered: List<BankTransaction>,
        ignoredIds: Set<Long>,
        totalOutcome: Long
    ): List<ExpenseCategorySlice> {
        if (totalOutcome <= 0L) return emptyList()

        val grouped = filtered
            .asSequence()
            .filter { it.id !in ignoredIds && it.kind == TransactionKind.OUTCOME && it.amountToman > 0L }
            .groupBy { it.type.trim().ifBlank { "برداشت" } }
            .map { (category, list) ->
                val sum = list.sumOf { it.amountToman }
                ExpenseCategorySlice(
                    category = category,
                    amountToman = sum,
                    count = list.size,
                    percentage = (sum.toFloat() / totalOutcome.toFloat()).coerceIn(0f, 1f)
                )
            }
            .sortedByDescending { it.amountToman }

        if (grouped.size <= 6) return grouped

        val topFive = grouped.take(5)
        val remainder = grouped.drop(5)
        val otherSum = remainder.sumOf { it.amountToman }
        val otherCount = remainder.sumOf { it.count }
        val otherSlice = ExpenseCategorySlice(
            category = appContext.getString(R.string.chart_other_categories),
            amountToman = otherSum,
            count = otherCount,
            percentage = (otherSum.toFloat() / totalOutcome.toFloat()).coerceIn(0f, 1f)
        )
        return topFive + otherSlice
    }

    private fun evaluateSpendingAlertsIfNeeded() {
        val state = _uiState.value
        if (!state.spendingAlertsEnabled || state.spendingAlertThresholds.isEmpty()) return
        if (state.storageStatus.unavailableKeys.isNotEmpty()) return

        viewModelScope.launch {
            val notifiedState = when (val readState = prefsRepository.getNotifiedAlertState()) {
                is PreferenceReadState.Loaded -> readState.value
                is PreferenceReadState.Missing -> readState.defaultValue
                is PreferenceReadState.Unavailable -> return@launch
            }
            val today = PersianDate.today()
            val updated = SpendingAlertNotifier.evaluateAndNotify(
                context = appContext,
                currentMonthOutcome = state.currentMonthOutcome,
                monthLabel = today.formatMonthYear(state.usePersianDigits),
                currentMonthKey = today.yearMonthKey(),
                alertsEnabled = state.spendingAlertsEnabled,
                thresholds = state.spendingAlertThresholds,
                notifiedState = notifiedState,
                persianDigits = state.usePersianDigits
            )
            if (updated != null) {
                prefsRepository.saveNotifiedAlertState(
                    monthKey = updated.monthKey,
                    notifiedThresholds = updated.notifiedThresholds
                )
            }
        }
    }

    fun setSpendingAlertsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            prefsRepository.setSpendingAlertsEnabled(enabled)
            if (enabled) {
                showSnackbar("هشدار سقف هزینه ماهانه فعال شد.")
            } else {
                showSnackbar("هشدار سقف هزینه ماهانه غیرفعال شد.")
            }
        }
    }

    fun addSpendingThreshold(rawDigits: String): String? {
        if (SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS in _uiState.value.storageStatus.unavailableKeys) {
            return appContext.getString(R.string.storage_error_save_failed)
        }
        val amount = Formatters.parseOptionalLong(rawDigits)
        if (amount == null || amount <= 0L) {
            return "لطفاً مبلغ معتبر (بزرگ‌تر از صفر) وارد کنید."
        }
        val existing = _uiState.value.spendingAlertThresholds
        if (amount in existing) {
            return "این مبلغ قبلاً در لیست هشدارها ثبت شده است."
        }
        val updated = (existing + amount).sorted()
        viewModelScope.launch {
            when (prefsRepository.saveSpendingAlertThresholds(updated)) {
                is PreferenceWriteResult.Success -> {
                    val formatted = Formatters.formatToman(amount, _uiState.value.usePersianDigits)
                    showSnackbar("آستانه هشدار «$formatted» اضافه شد.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar()
                }
            }
        }
        return null
    }

    fun removeSpendingThreshold(amount: Long) {
        if (SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS in _uiState.value.storageStatus.unavailableKeys) {
            showSaveFailureSnackbar()
            return
        }
        val updated = _uiState.value.spendingAlertThresholds.filterNot { it == amount }
        viewModelScope.launch {
            when (prefsRepository.saveSpendingAlertThresholds(updated)) {
                is PreferenceWriteResult.Success -> {
                    val notifiedState = prefsRepository.getNotifiedAlertState()
                    if (notifiedState is PreferenceReadState.Loaded && amount in notifiedState.value.notifiedThresholds) {
                        prefsRepository.saveNotifiedAlertState(
                            monthKey = notifiedState.value.monthKey,
                            notifiedThresholds = notifiedState.value.notifiedThresholds - amount
                        )
                    }
                    val formatted = Formatters.formatToman(amount, _uiState.value.usePersianDigits)
                    showSnackbar("آستانه «$formatted» حذف شد.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar()
                }
            }
        }
    }

    fun testSpendingAlertNotification() {
        val state = _uiState.value
        val sent = SpendingAlertNotifier.postTestNotification(
            context = appContext,
            currentMonthOutcome = state.currentMonthOutcome,
            persianDigits = state.usePersianDigits
        )
        if (sent) {
            showSnackbar("نوتیفیکیشن تست ارسال شد.")
        } else {
            showSnackbar(appContext.getString(R.string.alerts_permission_denied))
        }
    }

    private fun filterTransactions(
        source: List<BankTransaction>,
        filter: TransactionFilter
    ): List<BankTransaction> {
        val normQuery = SmsParser.normalizePersianText(filter.searchQuery).trim().lowercase()

        return source.filter { tx ->
            val kindOk = when (tx.kind) {
                TransactionKind.INCOME -> filter.includeIncome
                TransactionKind.OUTCOME -> filter.includeOutcome
                TransactionKind.OTHER -> filter.includeOther
            }
            if (!kindOk) return@filter false

            if (filter.selectedTypes.isNotEmpty() && tx.type !in filter.selectedTypes) {
                return@filter false
            }

            if (filter.selectedBanks.isNotEmpty() && tx.bankName !in filter.selectedBanks) {
                return@filter false
            }

            if (filter.minAmount != null && tx.amountToman < filter.minAmount) {
                return@filter false
            }
            if (filter.maxAmount != null && tx.amountToman > filter.maxAmount) {
                return@filter false
            }

            if (filter.minBalance != null) {
                val bal = tx.balanceToman ?: return@filter false
                if (bal < filter.minBalance) return@filter false
            }
            if (filter.maxBalance != null) {
                val bal = tx.balanceToman ?: return@filter false
                if (bal > filter.maxBalance) return@filter false
            }

            if (filter.fromDate != null && tx.persianDate < filter.fromDate) {
                return@filter false
            }
            if (filter.toDate != null && tx.persianDate > filter.toDate) {
                return@filter false
            }

            if (normQuery.isNotEmpty()) {
                val haystack = SmsParser.normalizePersianText(
                    "${tx.rawMessage} ${tx.type} ${tx.bankName} ${tx.senderAddress}"
                ).lowercase()
                if (!haystack.contains(normQuery)) return@filter false
            }

            true
        }
    }

    fun addBankSender(rawInput: String): String? {
        if (SensitivePreferenceKey.BANK_SENDERS in _uiState.value.storageStatus.unavailableKeys) {
            return appContext.getString(R.string.storage_error_save_failed)
        }
        val trimmed = SmsParser.sanitizeInput(rawInput, SmsParser.MAX_SENDER_LENGTH).trim()
        if (trimmed.isEmpty()) {
            return "لطفاً شماره یا نام فرستنده پیامک را وارد کنید."
        }
        val normalized = SmsParser.normalizeSender(trimmed)
        if (!SmsParser.isValidSender(normalized)) {
            return "شماره یا نام فرستنده باید حداقل ۲ کاراکتر معتبر داشته باشد."
        }
        val existing = _uiState.value.bankSenders
        if (existing.any { SmsParser.normalizeSender(it).equals(normalized, ignoreCase = true) }) {
            return "این فرستنده قبلاً اضافه شده است."
        }
        val updated = existing + normalized
        viewModelScope.launch {
            when (prefsRepository.saveBankSenders(updated)) {
                is PreferenceWriteResult.Success -> {
                    showSnackbar("فرستنده «$normalized» با موفقیت ذخیره شد.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar()
                }
            }
        }
        return null
    }

    fun removeBankSender(sender: String) {
        if (SensitivePreferenceKey.BANK_SENDERS in _uiState.value.storageStatus.unavailableKeys) {
            showSaveFailureSnackbar()
            return
        }
        val updated = _uiState.value.bankSenders.filterNot { it == sender }
        viewModelScope.launch {
            when (prefsRepository.saveBankSenders(updated)) {
                is PreferenceWriteResult.Success -> {
                    showSnackbar("فرستنده «$sender» حذف شد.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar()
                }
            }
        }
    }

    fun saveSmsPattern(pattern: SmsPattern, onSaved: () -> Unit = {}) {
        if (SensitivePreferenceKey.SMS_PATTERNS in _uiState.value.storageStatus.unavailableKeys) {
            showSaveFailureSnackbar()
            return
        }
        val current = _uiState.value.smsPatterns
        val exists = current.any { it.id == pattern.id }
        val updated = if (exists) {
            current.map { if (it.id == pattern.id) pattern else it }
        } else {
            listOf(pattern) + current
        }
        viewModelScope.launch {
            when (prefsRepository.saveSmsPatterns(updated)) {
                is PreferenceWriteResult.Success -> {
                    showSnackbar("الگوی «${pattern.name}» ذخیره شد.")
                    onSaved()
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar()
                }
            }
        }
    }

    fun togglePatternEnabled(patternId: String, enabled: Boolean) {
        if (SensitivePreferenceKey.SMS_PATTERNS in _uiState.value.storageStatus.unavailableKeys) {
            showSaveFailureSnackbar()
            return
        }
        val updated = _uiState.value.smsPatterns.map {
            if (it.id == patternId) it.copy(isEnabled = enabled) else it
        }
        viewModelScope.launch {
            if (prefsRepository.saveSmsPatterns(updated) is PreferenceWriteResult.Failure) {
                showSaveFailureSnackbar()
            }
        }
    }

    fun duplicatePattern(pattern: SmsPattern, onDuplicated: (SmsPattern) -> Unit = {}) {
        val copy = pattern.copy(
            id = "custom_${UUID.randomUUID()}",
            name = "${pattern.name} (کپی)",
            isBuiltIn = false,
            isEnabled = true
        )
        saveSmsPattern(copy) {
            onDuplicated(copy)
        }
    }

    fun deletePattern(patternId: String) {
        if (SensitivePreferenceKey.SMS_PATTERNS in _uiState.value.storageStatus.unavailableKeys) {
            showSaveFailureSnackbar()
            return
        }
        val target = _uiState.value.smsPatterns.firstOrNull { it.id == patternId } ?: return
        val updated = _uiState.value.smsPatterns.filterNot { it.id == patternId }
        viewModelScope.launch {
            when (prefsRepository.saveSmsPatterns(updated)) {
                is PreferenceWriteResult.Success -> {
                    showSnackbar("الگوی «${target.name}» حذف شد.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar()
                }
            }
        }
    }

    fun resetDefaultPatterns() {
        if (SensitivePreferenceKey.SMS_PATTERNS in _uiState.value.storageStatus.unavailableKeys) {
            showSaveFailureSnackbar()
            return
        }
        val customOnly = _uiState.value.smsPatterns.filter { !it.isBuiltIn }
        val restored = customOnly + DefaultSmsPatterns.allDefaults
        viewModelScope.launch {
            when (prefsRepository.saveSmsPatterns(restored)) {
                is PreferenceWriteResult.Success -> {
                    showSnackbar("الگوهای پیش‌فرض بازگردانی شدند.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar()
                }
            }
        }
    }

    fun getPatternById(patternId: String?): SmsPattern? {
        if (patternId.isNullOrBlank()) return null
        return _uiState.value.smsPatterns.firstOrNull { it.id == patternId }
    }

    fun testPattern(pattern: SmsPattern, sampleSms: String, sender: String = ""): BankTransaction {
        return SmsParser.parseWithPattern(
            id = 0L,
            rawMessage = sampleSms,
            senderAddress = sender.ifBlank { pattern.senderKeywords.firstOrNull().orEmpty() },
            timestampMillis = System.currentTimeMillis(),
            pattern = pattern
        )
    }

    fun analyzeMessageWithActivePatterns(sampleSms: String, sender: String = ""): BankTransaction {
        return SmsParser.parseMessage(
            id = 0L,
            rawMessage = sampleSms,
            senderAddress = sender,
            timestampMillis = System.currentTimeMillis(),
            patterns = _uiState.value.smsPatterns
        )
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            prefsRepository.setThemeMode(mode)
        }
    }

    fun setUsePersianDigits(enabled: Boolean) {
        viewModelScope.launch {
            prefsRepository.setUsePersianDigits(enabled)
        }
    }

    private fun showSaveFailureSnackbar() {
        showSnackbar(appContext.getString(R.string.storage_error_save_failed))
    }

    fun showSnackbar(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun consumeSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }
}
