package com.bankmanaging.app.viewmodel

import com.bankmanaging.app.data.CryptoError
import com.bankmanaging.app.data.NotifiedAlertState
import com.bankmanaging.app.data.PreferenceReadState
import com.bankmanaging.app.data.SensitivePreferenceKey
import com.bankmanaging.app.data.SensitivePreferencesSnapshot
import com.bankmanaging.app.model.SmsPattern
import com.bankmanaging.app.model.TransactionFilter

import com.bankmanaging.app.data.SmsParser
import com.bankmanaging.app.data.SmsReadResult
import com.bankmanaging.app.data.SmsRepository
import com.bankmanaging.app.model.BankTransaction
import com.bankmanaging.app.model.PersianDate
import com.bankmanaging.app.model.TransactionKind

/**
 * Pure decision logic enforcing financial data integrity when encrypted preferences are
 * Missing, Loaded, or Unavailable. Operates on an atomic [SensitivePreferencesSnapshot]
 * so all sensitive preference domains and [SensitivePreferencesSnapshot.pendingKeyCleanup]
 * are evaluated from the exact same DataStore emission.
 */
object FinancialDataIntegrity {

    data class FinancialReport(
        val allTransactions: List<BankTransaction>,
        val filteredTransactions: List<BankTransaction>,
        val financialMetricsAvailable: Boolean,
        val ignoredCountInFiltered: Int,
        val totalIncome: Long,
        val totalOutcome: Long,
        val netFlow: Long,
        val latestBalance: Long?,
        val currentMonthOutcome: Long,
        val expenseBreakdown: List<ExpenseCategorySlice>,
        val availableBanks: List<String>,
        val availableTypes: List<String>
    )

    sealed interface TransactionRefreshOutcome {
        data class Loaded(val report: FinancialReport) : TransactionRefreshOutcome
        data object BlockedByStorage : TransactionRefreshOutcome
        data object PermissionDenied : TransactionRefreshOutcome
        data object ReadError : TransactionRefreshOutcome
    }

    sealed interface SmsSourceResolution {
        data class Ready(
            val bankSenders: List<String>,
            val smsPatterns: List<SmsPattern>
        ) : SmsSourceResolution

        data class Blocked(
            val unavailableKeys: Map<SensitivePreferenceKey, CryptoError?>
        ) : SmsSourceResolution
    }

    sealed interface IgnoredIdsResolution {
        data class Ready(val ignoredIds: Set<Long>) : IgnoredIdsResolution
        data class Unavailable(val error: CryptoError?) : IgnoredIdsResolution
    }

    sealed interface SpendingAlertInputsResolution {
        data class Ready(
            val bankSenders: List<String>,
            val smsPatterns: List<SmsPattern>,
            val ignoredTransactionIds: Set<Long>,
            val thresholds: List<Long>,
            val notifiedState: NotifiedAlertState
        ) : SpendingAlertInputsResolution

        data class Blocked(
            val unavailableKeys: Map<SensitivePreferenceKey, CryptoError?>
        ) : SpendingAlertInputsResolution
    }

    enum class DashboardEmptyPresentation {
        SMS_PERMISSION_MISSING,
        STORAGE_UNAVAILABLE,
        NO_SENDERS_CONFIGURED,
        NO_TRANSACTIONS_THIS_MONTH,
        NO_MATCHING_TRANSACTIONS
    }

    fun resolveSmsSources(snapshot: SensitivePreferencesSnapshot): SmsSourceResolution {
        return resolveSmsSources(
            sendersState = snapshot.bankSenders,
            patternsState = snapshot.smsPatterns,
            pendingKeyCleanup = snapshot.pendingKeyCleanup
        )
    }

    fun resolveSmsSources(
        sendersState: PreferenceReadState<List<String>>,
        patternsState: PreferenceReadState<List<SmsPattern>>,
        pendingKeyCleanup: Boolean = false
    ): SmsSourceResolution {
        if (pendingKeyCleanup) {
            return SmsSourceResolution.Blocked(
                mapOf(
                    SensitivePreferenceKey.BANK_SENDERS to CryptoError.RecoveryPending,
                    SensitivePreferenceKey.SMS_PATTERNS to CryptoError.RecoveryPending
                )
            )
        }

        val unavailable = linkedMapOf<SensitivePreferenceKey, CryptoError?>()
        val senders = when (sendersState) {
            is PreferenceReadState.Loaded -> sendersState.value
            is PreferenceReadState.Missing -> sendersState.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[sendersState.key] = sendersState.error
                null
            }
        }
        val patterns = when (patternsState) {
            is PreferenceReadState.Loaded -> patternsState.value
            is PreferenceReadState.Missing -> patternsState.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[patternsState.key] = patternsState.error
                null
            }
        }

        if (unavailable.isNotEmpty() || senders == null || patterns == null) {
            return SmsSourceResolution.Blocked(unavailable)
        }
        return SmsSourceResolution.Ready(bankSenders = senders, smsPatterns = patterns)
    }

    fun resolveIgnoredIds(snapshot: SensitivePreferencesSnapshot): IgnoredIdsResolution {
        return resolveIgnoredIds(
            ignoredIdsState = snapshot.ignoredTransactionIds,
            pendingKeyCleanup = snapshot.pendingKeyCleanup
        )
    }

    fun resolveIgnoredIds(
        ignoredIdsState: PreferenceReadState<Set<Long>>,
        pendingKeyCleanup: Boolean = false
    ): IgnoredIdsResolution {
        if (pendingKeyCleanup) {
            return IgnoredIdsResolution.Unavailable(CryptoError.RecoveryPending)
        }
        return when (ignoredIdsState) {
            is PreferenceReadState.Loaded -> IgnoredIdsResolution.Ready(ignoredIdsState.value)
            is PreferenceReadState.Missing -> IgnoredIdsResolution.Ready(ignoredIdsState.defaultValue)
            is PreferenceReadState.Unavailable -> IgnoredIdsResolution.Unavailable(ignoredIdsState.error)
        }
    }

    fun canComputeFinancialTotals(snapshot: SensitivePreferencesSnapshot): Boolean {
        return canComputeFinancialTotals(
            sendersState = snapshot.bankSenders,
            patternsState = snapshot.smsPatterns,
            ignoredIdsState = snapshot.ignoredTransactionIds,
            pendingKeyCleanup = snapshot.pendingKeyCleanup
        )
    }

    /**
     * Financial totals (income, outcome, net flow, latest balance, monthly spend, pie chart)
     * are valid ONLY when SMS sources (senders + patterns) AND ignored transaction IDs are
     * all readable and no Keystore recovery cleanup is pending.
     */
    fun canComputeFinancialTotals(
        sendersState: PreferenceReadState<List<String>>,
        patternsState: PreferenceReadState<List<SmsPattern>>,
        ignoredIdsState: PreferenceReadState<Set<Long>>,
        pendingKeyCleanup: Boolean = false
    ): Boolean {
        if (pendingKeyCleanup) return false
        return sendersState !is PreferenceReadState.Unavailable &&
            patternsState !is PreferenceReadState.Unavailable &&
            ignoredIdsState !is PreferenceReadState.Unavailable
    }

    fun resolveSpendingAlertInputs(snapshot: SensitivePreferencesSnapshot): SpendingAlertInputsResolution {
        return resolveSpendingAlertInputs(
            sendersState = snapshot.bankSenders,
            patternsState = snapshot.smsPatterns,
            ignoredIdsState = snapshot.ignoredTransactionIds,
            thresholdsState = snapshot.spendingAlertThresholds,
            notifiedState = snapshot.notifiedAlertState,
            pendingKeyCleanup = snapshot.pendingKeyCleanup
        )
    }

    /**
     * Spending alert evaluation requires ALL five sensitive preferences to be readable
     * (Missing with documented default or Loaded), with no pending Keystore cleanup.
     */
    fun resolveSpendingAlertInputs(
        sendersState: PreferenceReadState<List<String>>,
        patternsState: PreferenceReadState<List<SmsPattern>>,
        ignoredIdsState: PreferenceReadState<Set<Long>>,
        thresholdsState: PreferenceReadState<List<Long>>,
        notifiedState: PreferenceReadState<NotifiedAlertState>,
        pendingKeyCleanup: Boolean = false
    ): SpendingAlertInputsResolution {
        if (pendingKeyCleanup) {
            return SpendingAlertInputsResolution.Blocked(
                mapOf(SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS to CryptoError.RecoveryPending)
            )
        }

        val unavailable = linkedMapOf<SensitivePreferenceKey, CryptoError?>()

        val senders = when (sendersState) {
            is PreferenceReadState.Loaded -> sendersState.value
            is PreferenceReadState.Missing -> sendersState.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[sendersState.key] = sendersState.error
                null
            }
        }
        val patterns = when (patternsState) {
            is PreferenceReadState.Loaded -> patternsState.value
            is PreferenceReadState.Missing -> patternsState.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[patternsState.key] = patternsState.error
                null
            }
        }
        val ignored = when (ignoredIdsState) {
            is PreferenceReadState.Loaded -> ignoredIdsState.value
            is PreferenceReadState.Missing -> ignoredIdsState.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[ignoredIdsState.key] = ignoredIdsState.error
                null
            }
        }
        val thresholds = when (thresholdsState) {
            is PreferenceReadState.Loaded -> thresholdsState.value
            is PreferenceReadState.Missing -> thresholdsState.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[thresholdsState.key] = thresholdsState.error
                null
            }
        }
        val notified = when (notifiedState) {
            is PreferenceReadState.Loaded -> notifiedState.value
            is PreferenceReadState.Missing -> notifiedState.defaultValue
            is PreferenceReadState.Unavailable -> {
                unavailable[notifiedState.key] = notifiedState.error
                null
            }
        }

        if (unavailable.isNotEmpty() ||
            senders == null ||
            patterns == null ||
            ignored == null ||
            thresholds == null ||
            notified == null
        ) {
            return SpendingAlertInputsResolution.Blocked(unavailable)
        }

        return SpendingAlertInputsResolution.Ready(
            bankSenders = senders,
            smsPatterns = patterns,
            ignoredTransactionIds = ignored,
            thresholds = thresholds,
            notifiedState = notified
        )
    }

    fun classifyDashboardEmptyState(
        hasSmsPermission: Boolean,
        smsProcessingBlocked: Boolean,
        hasConfiguredSenders: Boolean,
        filter: TransactionFilter
    ): DashboardEmptyPresentation {
        return when {
            smsProcessingBlocked -> DashboardEmptyPresentation.STORAGE_UNAVAILABLE
            !hasSmsPermission -> DashboardEmptyPresentation.SMS_PERMISSION_MISSING
            !hasConfiguredSenders -> DashboardEmptyPresentation.NO_SENDERS_CONFIGURED
            filter.isCurrentMonthRange -> DashboardEmptyPresentation.NO_TRANSACTIONS_THIS_MONTH
            else -> DashboardEmptyPresentation.NO_MATCHING_TRANSACTIONS
        }
    }

    fun filterTransactions(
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

    fun computeFinancialReport(
        all: List<BankTransaction>,
        filter: TransactionFilter,
        snapshot: SensitivePreferencesSnapshot,
        currentMonthRange: Pair<PersianDate, PersianDate> = PersianDate.currentMonthRange(),
        otherCategoriesLabel: String = "سایر هزینه‌ها"
    ): FinancialReport {
        val filtered = filterTransactions(all, filter)
        val banks = all.map { it.bankName }.filter { it.isNotBlank() }.distinct().sorted()
        val types = all.map { it.type }.filter { it.isNotBlank() }.distinct().sorted()

        val canComputeTotals = canComputeFinancialTotals(snapshot)
        val ignoredResolution = resolveIgnoredIds(snapshot)

        if (!canComputeTotals || ignoredResolution !is IgnoredIdsResolution.Ready) {
            return FinancialReport(
                allTransactions = all,
                filteredTransactions = filtered,
                financialMetricsAvailable = false,
                ignoredCountInFiltered = 0,
                totalIncome = 0L,
                totalOutcome = 0L,
                netFlow = 0L,
                latestBalance = null,
                currentMonthOutcome = 0L,
                expenseBreakdown = emptyList(),
                availableBanks = banks,
                availableTypes = types
            )
        }

        val ignoredIds = ignoredResolution.ignoredIds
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

        val (monthStart, monthEnd) = currentMonthRange
        var currentMonthOutcome = 0L
        for (tx in all) {
            if (tx.id in ignoredIds) continue
            if (tx.kind != TransactionKind.OUTCOME) continue
            if (tx.persianDate < monthStart || tx.persianDate > monthEnd) continue
            currentMonthOutcome = SmsParser.safeAdd(currentMonthOutcome, tx.amountToman)
        }

        val expenseBreakdown = computeExpenseBreakdown(
            filtered = filtered,
            ignoredIds = ignoredIds,
            totalOutcome = sumOutcome,
            otherCategoriesLabel = otherCategoriesLabel
        )

        return FinancialReport(
            allTransactions = all,
            filteredTransactions = filtered,
            financialMetricsAvailable = true,
            ignoredCountInFiltered = ignoredInFiltered,
            totalIncome = sumIncome,
            totalOutcome = sumOutcome,
            netFlow = sumIncome - sumOutcome,
            latestBalance = latestBalance,
            currentMonthOutcome = currentMonthOutcome,
            expenseBreakdown = expenseBreakdown,
            availableBanks = banks,
            availableTypes = types
        )
    }

    private fun computeExpenseBreakdown(
        filtered: List<BankTransaction>,
        ignoredIds: Set<Long>,
        totalOutcome: Long,
        otherCategoriesLabel: String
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
            category = otherCategoriesLabel,
            amountToman = otherSum,
            count = otherCount,
            percentage = (otherSum.toFloat() / totalOutcome.toFloat()).coerceIn(0f, 1f)
        )
        return topFive + otherSlice
    }

    suspend fun executeTransactionRefresh(
        snapshot: SensitivePreferencesSnapshot,
        filter: TransactionFilter,
        smsRepository: SmsRepository,
        currentMonthRange: Pair<PersianDate, PersianDate> = PersianDate.currentMonthRange(),
        otherCategoriesLabel: String = "سایر هزینه‌ها"
    ): TransactionRefreshOutcome {
        val sources = resolveSmsSources(snapshot)
        if (sources !is SmsSourceResolution.Ready) {
            return TransactionRefreshOutcome.BlockedByStorage
        }
        return when (val read = smsRepository.readBankTransactionsResult(sources.bankSenders, sources.smsPatterns)) {
            is SmsReadResult.PermissionDenied -> TransactionRefreshOutcome.PermissionDenied
            is SmsReadResult.Error -> TransactionRefreshOutcome.ReadError
            is SmsReadResult.Success -> {
                val report = computeFinancialReport(
                    all = read.transactions,
                    filter = filter,
                    snapshot = snapshot,
                    currentMonthRange = currentMonthRange,
                    otherCategoriesLabel = otherCategoriesLabel
                )
                TransactionRefreshOutcome.Loaded(report)
            }
        }
    }
}
