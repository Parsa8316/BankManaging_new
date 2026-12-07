package com.bankmanaging.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bankmanaging.app.R
import com.bankmanaging.app.data.PreferencesRepository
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

    init {
        SpendingAlertNotifier.ensureChannel(appContext)

        // Safely migrate any pre-existing plaintext sensitive prefs to Keystore-encrypted form
        viewModelScope.launch {
            prefsRepository.migrateLegacySensitivePrefsIfNeeded()
        }

        // Observe SMS source preferences (senders & patterns) -> re-read SMS inbox
        viewModelScope.launch {
            combine(
                prefsRepository.bankSenders,
                prefsRepository.smsPatterns
            ) { senders, patterns ->
                senders to patterns
            }.collect { (senders, patterns) ->
                _uiState.update { current ->
                    current.copy(
                        bankSenders = senders,
                        smsPatterns = patterns
                    )
                }
                refreshTransactions(senders, patterns)
            }
        }

        // Observe display, ignore list, and alert preferences -> instant recalculation
        viewModelScope.launch {
            combine(
                prefsRepository.themeMode,
                prefsRepository.usePersianDigits,
                prefsRepository.ignoredTransactionIds,
                prefsRepository.spendingAlertsEnabled,
                prefsRepository.spendingAlertThresholds
            ) { themeMode, persianDigits, ignoredIds, alertsEnabled, thresholds ->
                UiPrefsSnapshot(
                    themeMode = themeMode,
                    persianDigits = persianDigits,
                    ignoredIds = ignoredIds,
                    alertsEnabled = alertsEnabled,
                    thresholds = thresholds
                )
            }.collect { snap ->
                _uiState.update { current ->
                    current.copy(
                        themeMode = snap.themeMode,
                        usePersianDigits = snap.persianDigits,
                        ignoredTransactionIds = snap.ignoredIds,
                        spendingAlertsEnabled = snap.alertsEnabled,
                        spendingAlertThresholds = snap.thresholds
                    )
                }
                val state = _uiState.value
                applyTransactionsAndFilter(
                    all = state.allTransactions,
                    filter = state.filter,
                    ignoredIds = snap.ignoredIds
                )
                evaluateSpendingAlertsIfNeeded()
            }
        }
    }

    private data class UiPrefsSnapshot(
        val themeMode: ThemeMode,
        val persianDigits: Boolean,
        val ignoredIds: Set<Long>,
        val alertsEnabled: Boolean,
        val thresholds: List<Long>
    )

    fun onPermissionResult(granted: Boolean) {
        _uiState.update { it.copy(hasSmsPermission = granted) }
        if (granted) {
            refreshTransactions()
        }
    }

    fun refreshTransactions(
        sendersOverride: List<String>? = null,
        patternsOverride: List<SmsPattern>? = null
    ) {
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
        val currentIgnored = _uiState.value.ignoredTransactionIds
        val nowIgnored = transactionId !in currentIgnored
        val updated = if (nowIgnored) {
            currentIgnored + transactionId
        } else {
            currentIgnored - transactionId
        }
        viewModelScope.launch {
            prefsRepository.saveIgnoredTransactionIds(updated)
            val msg = appContext.getString(
                if (nowIgnored) R.string.tx_ignored_snackbar else R.string.tx_restored_snackbar
            )
            showSnackbar(msg)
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

        viewModelScope.launch {
            val notifiedState = prefsRepository.getNotifiedAlertState()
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
            prefsRepository.saveSpendingAlertThresholds(updated)
            val formatted = Formatters.formatToman(amount, _uiState.value.usePersianDigits)
            showSnackbar("آستانه هشدار «$formatted» اضافه شد.")
        }
        return null
    }

    fun removeSpendingThreshold(amount: Long) {
        val updated = _uiState.value.spendingAlertThresholds.filterNot { it == amount }
        viewModelScope.launch {
            prefsRepository.saveSpendingAlertThresholds(updated)
            val notified = prefsRepository.getNotifiedAlertState()
            if (amount in notified.notifiedThresholds) {
                prefsRepository.saveNotifiedAlertState(
                    monthKey = notified.monthKey,
                    notifiedThresholds = notified.notifiedThresholds - amount
                )
            }
            val formatted = Formatters.formatToman(amount, _uiState.value.usePersianDigits)
            showSnackbar("آستانه «$formatted» حذف شد.")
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
            prefsRepository.saveBankSenders(updated)
            showSnackbar("فرستنده «$normalized» با موفقیت ذخیره شد.")
        }
        return null
    }

    fun removeBankSender(sender: String) {
        val updated = _uiState.value.bankSenders.filterNot { it == sender }
        viewModelScope.launch {
            prefsRepository.saveBankSenders(updated)
            showSnackbar("فرستنده «$sender» حذف شد.")
        }
    }

    fun saveSmsPattern(pattern: SmsPattern) {
        val current = _uiState.value.smsPatterns
        val exists = current.any { it.id == pattern.id }
        val updated = if (exists) {
            current.map { if (it.id == pattern.id) pattern else it }
        } else {
            listOf(pattern) + current
        }
        viewModelScope.launch {
            prefsRepository.saveSmsPatterns(updated)
            showSnackbar("الگوی «${pattern.name}» ذخیره شد.")
        }
    }

    fun togglePatternEnabled(patternId: String, enabled: Boolean) {
        val updated = _uiState.value.smsPatterns.map {
            if (it.id == patternId) it.copy(isEnabled = enabled) else it
        }
        viewModelScope.launch {
            prefsRepository.saveSmsPatterns(updated)
        }
    }

    fun duplicatePattern(pattern: SmsPattern): SmsPattern {
        val copy = pattern.copy(
            id = "custom_${UUID.randomUUID()}",
            name = "${pattern.name} (کپی)",
            isBuiltIn = false,
            isEnabled = true
        )
        saveSmsPattern(copy)
        return copy
    }

    fun deletePattern(patternId: String) {
        val target = _uiState.value.smsPatterns.firstOrNull { it.id == patternId } ?: return
        val updated = _uiState.value.smsPatterns.filterNot { it.id == patternId }
        viewModelScope.launch {
            prefsRepository.saveSmsPatterns(updated)
            showSnackbar("الگوی «${target.name}» حذف شد.")
        }
    }

    fun resetDefaultPatterns() {
        val customOnly = _uiState.value.smsPatterns.filter { !it.isBuiltIn }
        val restored = customOnly + DefaultSmsPatterns.allDefaults
        viewModelScope.launch {
            prefsRepository.saveSmsPatterns(restored)
            showSnackbar("الگوهای پیش‌فرض بازگردانی شدند.")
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

    fun showSnackbar(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun consumeSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }
}
