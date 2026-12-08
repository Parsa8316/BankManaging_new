package com.bankmanaging.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bankmanaging.app.R
import com.bankmanaging.app.data.AlertCommitResult
import com.bankmanaging.app.data.AndroidSpendingAlertDispatcher
import com.bankmanaging.app.data.CryptoError
import com.bankmanaging.app.data.MigrationResult
import com.bankmanaging.app.data.NotificationDispatchResult
import com.bankmanaging.app.data.PreferenceReadState
import com.bankmanaging.app.data.PreferenceWriteResult
import com.bankmanaging.app.data.PreferencesRepository
import com.bankmanaging.app.data.RecoveryResult
import com.bankmanaging.app.data.SensitivePreferenceKey
import com.bankmanaging.app.data.SensitivePreferencesSnapshot
import com.bankmanaging.app.data.SettingWriteResult
import com.bankmanaging.app.data.SmsParser
import com.bankmanaging.app.data.SmsReadResult
import com.bankmanaging.app.data.SmsRepository
import com.bankmanaging.app.data.SpendingAlertNotifier
import com.bankmanaging.app.data.ThemeMode
import com.bankmanaging.app.model.BankTransaction
import com.bankmanaging.app.model.DefaultSmsPatterns
import com.bankmanaging.app.model.PersianDate
import com.bankmanaging.app.model.SmsPattern
import com.bankmanaging.app.model.TransactionFilter
import com.bankmanaging.app.ui.util.Formatters
import kotlinx.coroutines.Job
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
    val migrationFailed: Boolean = false,
    val pendingKeyCleanup: Boolean = false
) {
    val hasAnyIssue: Boolean
        get() = unavailableKeys.isNotEmpty() || migrationFailed || pendingKeyCleanup

    val canOfferControlledReset: Boolean
        get() = unavailableKeys.isNotEmpty() && !pendingKeyCleanup

    val canRetryPendingKeyCleanup: Boolean
        get() = pendingKeyCleanup
}

data class BankUiState(
    val hasSmsPermission: Boolean = false,
    val isLoading: Boolean = false,
    val smsProcessingBlocked: Boolean = false,
    val financialMetricsAvailable: Boolean = true,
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

    // Single atomic sensitive preferences snapshot derived from ONE DataStore Preferences emission
    private val sensitiveSnapshotFlow = MutableStateFlow(SensitivePreferencesSnapshot.initialDefault())
    private val migrationFailedFlag = MutableStateFlow(false)
    private var lastReportedStorageIssueKey: String? = null
    private var lastLoadedSmsSourceKey: Pair<List<String>, List<SmsPattern>>? = null
    private var refreshJob: Job? = null

    init {
        SpendingAlertNotifier.ensureChannel(appContext)

        // Safely migrate any pre-existing plaintext sensitive prefs to Keystore-encrypted form
        viewModelScope.launch {
            runLegacyMigration()
        }

        // Consolidate sensitive storage status from the unified snapshot + migration flag
        viewModelScope.launch {
            combine(
                sensitiveSnapshotFlow,
                migrationFailedFlag
            ) { snapshot, migFailed ->
                val unavailable = snapshot.unavailableKeys
                SensitiveStorageStatus(
                    unavailableKeys = unavailable.keys.toSet(),
                    hasKeyUnavailableError = unavailable.values.any { it?.isKeyUnavailable == true },
                    migrationFailed = migFailed && !snapshot.pendingKeyCleanup,
                    pendingKeyCleanup = snapshot.pendingKeyCleanup
                )
            }.collect { status ->
                _uiState.update { it.copy(storageStatus = status) }
                val signature = "${status.unavailableKeys.sortedBy { it.ordinal }}|" +
                    "${status.hasKeyUnavailableError}|${status.migrationFailed}|${status.pendingKeyCleanup}"
                if (!status.hasAnyIssue) {
                    lastReportedStorageIssueKey = null
                } else if (signature != lastReportedStorageIssueKey) {
                    lastReportedStorageIssueKey = signature
                    val message = when {
                        status.pendingKeyCleanup -> appContext.getString(R.string.storage_error_partial_cleanup_body)
                        status.hasKeyUnavailableError -> appContext.getString(R.string.storage_error_key_unavailable_body)
                        status.unavailableKeys.isNotEmpty() -> appContext.getString(R.string.storage_error_unavailable_body)
                        else -> appContext.getString(R.string.storage_error_migration_body)
                    }
                    showSnackbar(message)
                }
            }
        }

        // Observe ALL sensitive preferences and recovery marker atomically from ONE DataStore emission
        viewModelScope.launch {
            prefsRepository.sensitivePreferencesSnapshot.collect { snapshot ->
                sensitiveSnapshotFlow.value = snapshot

                val displaySenders = when (val state = snapshot.bankSenders) {
                    is PreferenceReadState.Loaded -> state.value
                    is PreferenceReadState.Missing -> state.defaultValue
                    is PreferenceReadState.Unavailable -> emptyList()
                }
                val displayPatterns = when (val state = snapshot.smsPatterns) {
                    is PreferenceReadState.Loaded -> state.value
                    is PreferenceReadState.Missing -> state.defaultValue
                    is PreferenceReadState.Unavailable -> emptyList()
                }
                val displayIgnored = when (val res = FinancialDataIntegrity.resolveIgnoredIds(snapshot)) {
                    is FinancialDataIntegrity.IgnoredIdsResolution.Ready -> res.ignoredIds
                    is FinancialDataIntegrity.IgnoredIdsResolution.Unavailable -> emptySet()
                }
                val displayThresholds = when (val state = snapshot.spendingAlertThresholds) {
                    is PreferenceReadState.Loaded -> state.value
                    is PreferenceReadState.Missing -> state.defaultValue
                    is PreferenceReadState.Unavailable -> emptyList()
                }

                when (val sourceResolution = FinancialDataIntegrity.resolveSmsSources(snapshot)) {
                    is FinancialDataIntegrity.SmsSourceResolution.Ready -> {
                        val sourceKey = sourceResolution.bankSenders to sourceResolution.smsPatterns
                        val needsInboxReload = lastLoadedSmsSourceKey == null ||
                            lastLoadedSmsSourceKey != sourceKey ||
                            _uiState.value.smsProcessingBlocked

                        _uiState.update { current ->
                            current.copy(
                                smsProcessingBlocked = false,
                                bankSenders = sourceResolution.bankSenders,
                                smsPatterns = sourceResolution.smsPatterns,
                                ignoredTransactionIds = displayIgnored,
                                spendingAlertThresholds = displayThresholds,
                                spendingAlertsEnabled = snapshot.spendingAlertsEnabled
                            )
                        }

                        if (needsInboxReload) {
                            lastLoadedSmsSourceKey = sourceKey
                            refreshTransactions(snapshot)
                        } else {
                            val state = _uiState.value
                            applyTransactionsAndFilter(
                                all = state.allTransactions,
                                filter = state.filter,
                                snapshot = snapshot
                            )
                            evaluateSpendingAlertsIfNeeded(snapshot)
                        }
                    }

                    is FinancialDataIntegrity.SmsSourceResolution.Blocked -> {
                        lastLoadedSmsSourceKey = null
                        _uiState.update { current ->
                            current.copy(
                                isLoading = false,
                                smsProcessingBlocked = true,
                                financialMetricsAvailable = false,
                                bankSenders = displaySenders,
                                smsPatterns = displayPatterns,
                                ignoredTransactionIds = displayIgnored,
                                spendingAlertThresholds = displayThresholds,
                                spendingAlertsEnabled = snapshot.spendingAlertsEnabled,
                                allTransactions = emptyList(),
                                filteredTransactions = emptyList(),
                                ignoredCountInFiltered = 0,
                                totalIncome = 0L,
                                totalOutcome = 0L,
                                netFlow = 0L,
                                latestBalance = null,
                                currentMonthOutcome = 0L,
                                expenseBreakdown = emptyList(),
                                availableBanks = emptyList(),
                                availableTypes = emptyList()
                            )
                        }
                    }
                }
            }
        }

        // Observe ordinary non-sensitive display preferences separately
        viewModelScope.launch {
            combine(
                prefsRepository.themeMode,
                prefsRepository.usePersianDigits
            ) { themeMode, persianDigits ->
                themeMode to persianDigits
            }.collect { (themeMode, persianDigits) ->
                _uiState.update { current ->
                    current.copy(
                        themeMode = themeMode,
                        usePersianDigits = persianDigits
                    )
                }
            }
        }
    }

    private suspend fun runLegacyMigration() {
        when (val result = prefsRepository.migrateLegacySensitivePrefsIfNeeded()) {
            is MigrationResult.NotNeeded,
            is MigrationResult.Migrated -> {
                migrationFailedFlag.value = false
            }
            is MigrationResult.Failed -> {
                migrationFailedFlag.value = !result.failedKeys.values.any { it is CryptoError.RecoveryPending }
            }
        }
    }

    fun retrySensitiveStorageRecovery() {
        lastReportedStorageIssueKey = null
        viewModelScope.launch {
            val currentSnapshot = sensitiveSnapshotFlow.value
            if (currentSnapshot.pendingKeyCleanup) {
                handleRecoveryResult(prefsRepository.retryPendingKeyCleanup())
                return@launch
            }
            runLegacyMigration()
            val refreshedSnapshot = sensitiveSnapshotFlow.value
            if (FinancialDataIntegrity.resolveSmsSources(refreshedSnapshot) is FinancialDataIntegrity.SmsSourceResolution.Ready) {
                refreshTransactions(refreshedSnapshot)
            }
        }
    }

    fun retryPendingKeyCleanup() {
        viewModelScope.launch {
            handleRecoveryResult(prefsRepository.retryPendingKeyCleanup())
        }
    }

    fun resetUnrecoverableSensitivePreferences(userConfirmed: Boolean = true) {
        viewModelScope.launch {
            val result = prefsRepository.resetUnrecoverableSensitivePreferences(userConfirmed = userConfirmed)
            handleRecoveryResult(result)
        }
    }

    private fun handleRecoveryResult(result: RecoveryResult) {
        when (result) {
            is RecoveryResult.Success -> {
                migrationFailedFlag.value = false
                lastReportedStorageIssueKey = null
                showSnackbar(appContext.getString(R.string.storage_reset_success))
            }
            is RecoveryResult.ConfirmationRequired -> Unit
            is RecoveryResult.KeystoreUnavailableBeforeClear -> {
                showSnackbar(appContext.getString(R.string.storage_reset_keystore_unavailable_before_clear))
            }
            is RecoveryResult.DataStoreClearFailed -> {
                showSnackbar(appContext.getString(R.string.storage_reset_datastore_failed))
            }
            is RecoveryResult.PartialKeyCleanupFailed -> {
                showSnackbar(appContext.getString(R.string.storage_reset_partial_cleanup_failed))
            }
            is RecoveryResult.UnexpectedFailure -> {
                showSnackbar(appContext.getString(R.string.storage_reset_unexpected_failed))
            }
        }
    }

    fun onPermissionResult(granted: Boolean) {
        _uiState.update { it.copy(hasSmsPermission = granted) }
        if (granted && !_uiState.value.smsProcessingBlocked) {
            refreshTransactions()
        } else if (!granted) {
            clearTransactionsForMissingPermission()
        }
    }

    /**
     * Re-checks READ_SMS permission when returning to the app (e.g. after granting or revoking
     * permission in Android System Settings), automatically reloading transactions without
     * requiring reinstall or settings reset.
     */
    fun syncSmsPermissionState() {
        val grantedNow = smsRepository.hasSmsPermission()
        val wasGranted = _uiState.value.hasSmsPermission
        if (grantedNow != wasGranted) {
            _uiState.update { it.copy(hasSmsPermission = grantedNow) }
            if (grantedNow && !_uiState.value.smsProcessingBlocked) {
                refreshTransactions()
            } else if (!grantedNow) {
                clearTransactionsForMissingPermission()
            }
        }
    }

    private fun clearTransactionsForMissingPermission() {
        refreshJob?.cancel()
        _uiState.update {
            it.copy(
                hasSmsPermission = false,
                isLoading = false,
                allTransactions = emptyList(),
                filteredTransactions = emptyList(),
                ignoredCountInFiltered = 0,
                totalIncome = 0L,
                totalOutcome = 0L,
                netFlow = 0L,
                latestBalance = null,
                currentMonthOutcome = 0L,
                expenseBreakdown = emptyList(),
                availableBanks = emptyList(),
                availableTypes = emptyList()
            )
        }
    }

    fun refreshTransactions(
        snapshotOverride: SensitivePreferencesSnapshot? = null,
        userInitiated: Boolean = false
    ) {
        val snapshot = snapshotOverride ?: sensitiveSnapshotFlow.value
        val sourceResolution = FinancialDataIntegrity.resolveSmsSources(snapshot)
        if (sourceResolution !is FinancialDataIntegrity.SmsSourceResolution.Ready) {
            refreshJob?.cancel()
            _uiState.update {
                it.copy(
                    isLoading = false,
                    smsProcessingBlocked = true,
                    financialMetricsAvailable = false,
                    allTransactions = emptyList(),
                    filteredTransactions = emptyList(),
                    totalIncome = 0L,
                    totalOutcome = 0L,
                    netFlow = 0L,
                    latestBalance = null,
                    currentMonthOutcome = 0L,
                    expenseBreakdown = emptyList()
                )
            }
            return
        }

        val hasPerm = smsRepository.hasSmsPermission()
        _uiState.update { it.copy(hasSmsPermission = hasPerm, isLoading = true) }
        if (!hasPerm) {
            clearTransactionsForMissingPermission()
            if (userInitiated) {
                showSnackbar(appContext.getString(R.string.permission_sms_required_error))
            }
            return
        }

        val senders = sourceResolution.bankSenders
        val patterns = sourceResolution.smsPatterns
        val requestedSources = senders to patterns

        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            when (val readResult = smsRepository.readBankTransactionsResult(senders, patterns)) {
                is SmsReadResult.PermissionDenied -> {
                    clearTransactionsForMissingPermission()
                    showSnackbar(appContext.getString(R.string.permission_sms_required_error))
                }
                is SmsReadResult.Error -> {
                    _uiState.update { it.copy(isLoading = false) }
                    showSnackbar(appContext.getString(R.string.sms_read_error_snackbar))
                }
                is SmsReadResult.Success -> {
                    // Re-check live snapshot after async inbox read:
                    // - If storage became blocked, discard results safely.
                    // - If SMS sources (senders/patterns) changed mid-read, reload with the new sources.
                    // - If only non-source state changed (e.g. legacy migration completed, alert toggle,
                    //   or ignored IDs updated), keep the read transactions and apply the latest snapshot.
                    val currentSnapshot = sensitiveSnapshotFlow.value
                    val liveSources = FinancialDataIntegrity.resolveSmsSources(currentSnapshot)
                    if (liveSources !is FinancialDataIntegrity.SmsSourceResolution.Ready) {
                        _uiState.update { it.copy(isLoading = false) }
                        return@launch
                    }
                    if ((liveSources.bankSenders to liveSources.smsPatterns) != requestedSources) {
                        lastLoadedSmsSourceKey = liveSources.bankSenders to liveSources.smsPatterns
                        refreshTransactions(snapshotOverride = currentSnapshot, userInitiated = false)
                        return@launch
                    }
                    val latest = _uiState.value
                    applyTransactionsAndFilter(readResult.transactions, latest.filter, currentSnapshot)
                    evaluateSpendingAlertsIfNeeded(currentSnapshot)
                }
            }
        }
    }

    fun updateFilter(newFilter: TransactionFilter) {
        val state = _uiState.value
        applyTransactionsAndFilter(state.allTransactions, newFilter, sensitiveSnapshotFlow.value)
    }

    fun updateSearchQuery(query: String) {
        val state = _uiState.value
        val updated = state.filter.copy(searchQuery = query)
        applyTransactionsAndFilter(state.allTransactions, updated, sensitiveSnapshotFlow.value)
    }

    fun selectCurrentMonth() {
        val (start, end) = PersianDate.currentMonthRange()
        val state = _uiState.value
        val updated = state.filter.copy(fromDate = start, toDate = end)
        applyTransactionsAndFilter(state.allTransactions, updated, sensitiveSnapshotFlow.value)
    }

    fun selectPreviousMonth() {
        val (start, end) = PersianDate.previousMonthRange()
        val state = _uiState.value
        val updated = state.filter.copy(fromDate = start, toDate = end)
        applyTransactionsAndFilter(state.allTransactions, updated, sensitiveSnapshotFlow.value)
    }

    fun selectAllMonths() {
        val state = _uiState.value
        val updated = state.filter.copy(fromDate = null, toDate = null)
        applyTransactionsAndFilter(state.allTransactions, updated, sensitiveSnapshotFlow.value)
    }

    fun resetFilter() {
        val state = _uiState.value
        applyTransactionsAndFilter(state.allTransactions, TransactionFilter(), sensitiveSnapshotFlow.value)
    }

    fun toggleIgnoreTransaction(transactionId: Long) {
        val snapshot = sensitiveSnapshotFlow.value
        if (snapshot.pendingKeyCleanup) {
            showSaveFailureSnackbar(isPendingCleanup = true)
            return
        }
        val currentIgnored = when (val res = FinancialDataIntegrity.resolveIgnoredIds(snapshot)) {
            is FinancialDataIntegrity.IgnoredIdsResolution.Ready -> res.ignoredIds
            is FinancialDataIntegrity.IgnoredIdsResolution.Unavailable -> {
                showSaveFailureSnackbar(isPendingCleanup = res.error is CryptoError.RecoveryPending)
                return
            }
        }
        val nowIgnored = transactionId !in currentIgnored
        val updated = if (nowIgnored) {
            currentIgnored + transactionId
        } else {
            currentIgnored - transactionId
        }
        viewModelScope.launch {
            when (val result = prefsRepository.saveIgnoredTransactionIds(updated)) {
                is PreferenceWriteResult.Success -> {
                    val msg = appContext.getString(
                        if (nowIgnored) R.string.tx_ignored_snackbar else R.string.tx_restored_snackbar
                    )
                    showSnackbar(msg)
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar(isPendingCleanup = result.error is CryptoError.RecoveryPending)
                }
            }
        }
    }

    private fun applyTransactionsAndFilter(
        all: List<BankTransaction>,
        filter: TransactionFilter,
        snapshot: SensitivePreferencesSnapshot
    ) {
        val smsReady = FinancialDataIntegrity.resolveSmsSources(snapshot) is
            FinancialDataIntegrity.SmsSourceResolution.Ready

        if (!smsReady) {
            _uiState.update {
                it.copy(
                    isLoading = false,
                    smsProcessingBlocked = true,
                    financialMetricsAvailable = false,
                    allTransactions = emptyList(),
                    filteredTransactions = emptyList(),
                    ignoredCountInFiltered = 0,
                    totalIncome = 0L,
                    totalOutcome = 0L,
                    netFlow = 0L,
                    latestBalance = null,
                    currentMonthOutcome = 0L,
                    expenseBreakdown = emptyList(),
                    availableBanks = emptyList(),
                    availableTypes = emptyList(),
                    filter = filter
                )
            }
            return
        }

        val report = FinancialDataIntegrity.computeFinancialReport(
            all = all,
            filter = filter,
            snapshot = snapshot,
            otherCategoriesLabel = appContext.getString(R.string.chart_other_categories)
        )

        _uiState.update {
            it.copy(
                isLoading = false,
                smsProcessingBlocked = false,
                financialMetricsAvailable = report.financialMetricsAvailable,
                allTransactions = report.allTransactions,
                filteredTransactions = report.filteredTransactions,
                ignoredCountInFiltered = report.ignoredCountInFiltered,
                totalIncome = report.totalIncome,
                totalOutcome = report.totalOutcome,
                netFlow = report.netFlow,
                latestBalance = report.latestBalance,
                currentMonthOutcome = report.currentMonthOutcome,
                expenseBreakdown = report.expenseBreakdown,
                availableBanks = report.availableBanks,
                availableTypes = report.availableTypes,
                filter = filter
            )
        }
    }

    private fun evaluateSpendingAlertsIfNeeded(snapshot: SensitivePreferencesSnapshot) {
        val state = _uiState.value
        if (!snapshot.spendingAlertsEnabled || !state.financialMetricsAvailable || state.smsProcessingBlocked) {
            return
        }

        val initialCheck = FinancialDataIntegrity.resolveSpendingAlertInputs(snapshot)
        if (initialCheck !is FinancialDataIntegrity.SpendingAlertInputsResolution.Ready) return
        if (initialCheck.thresholds.isEmpty()) return

        val expectedRevision = snapshot.configRevision
        val monthOutcome = state.currentMonthOutcome
        val dispatcher = AndroidSpendingAlertDispatcher(appContext)

        viewModelScope.launch {
            val today = PersianDate.today()
            val result = prefsRepository.evaluateAndCommitSpendingAlerts(
                expectedConfigRevision = expectedRevision,
                currentMonthOutcome = monthOutcome,
                currentMonthKey = today.yearMonthKey(),
                monthLabelProvider = { persianDigits -> today.formatMonthYear(persianDigits) },
                canPostNotifications = {
                    SpendingAlertNotifier.hasNotificationPermission(appContext)
                },
                dispatcher = dispatcher
            )
            if (result is AlertCommitResult.PersistenceFailed) {
                showSaveFailureSnackbar(isPendingCleanup = result.failure.error is CryptoError.RecoveryPending)
            }
        }
    }

    fun setSpendingAlertsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            when (prefsRepository.setSpendingAlertsEnabled(enabled)) {
                is SettingWriteResult.Success -> {
                    val msgRes = if (enabled) {
                        R.string.alerts_enabled_success
                    } else {
                        R.string.alerts_disabled_success
                    }
                    showSnackbar(appContext.getString(msgRes))
                }
                is SettingWriteResult.Failure -> {
                    showSnackbar(appContext.getString(R.string.alerts_toggle_save_failed))
                }
            }
        }
    }

    fun addSpendingThreshold(rawDigits: String): String? {
        val snapshot = sensitiveSnapshotFlow.value
        if (snapshot.pendingKeyCleanup) {
            return appContext.getString(R.string.storage_reset_partial_cleanup_failed)
        }
        val existing = when (val state = snapshot.spendingAlertThresholds) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                return appContext.getString(R.string.storage_error_save_failed)
            }
        }
        val amount = Formatters.parseOptionalLong(rawDigits)
        if (amount == null || amount <= 0L) {
            return "لطفاً مبلغ معتبر (بزرگ‌تر از صفر) وارد کنید."
        }
        if (amount in existing) {
            return "این مبلغ قبلاً در لیست هشدارها ثبت شده است."
        }
        val updated = (existing + amount).sorted()
        viewModelScope.launch {
            when (val result = prefsRepository.saveSpendingAlertThresholds(updated)) {
                is PreferenceWriteResult.Success -> {
                    val formatted = Formatters.formatToman(amount, _uiState.value.usePersianDigits)
                    showSnackbar("آستانه هشدار «$formatted» اضافه شد.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar(isPendingCleanup = result.error is CryptoError.RecoveryPending)
                }
            }
        }
        return null
    }

    fun removeSpendingThreshold(amount: Long) {
        val snapshot = sensitiveSnapshotFlow.value
        if (snapshot.pendingKeyCleanup) {
            showSaveFailureSnackbar(isPendingCleanup = true)
            return
        }
        val existing = when (val state = snapshot.spendingAlertThresholds) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                showSaveFailureSnackbar()
                return
            }
        }
        val updated = existing.filterNot { it == amount }
        viewModelScope.launch {
            when (val result = prefsRepository.saveSpendingAlertThresholds(updated)) {
                is PreferenceWriteResult.Success -> {
                    prefsRepository.removeNotifiedThresholdIfPresent(amount)
                    val formatted = Formatters.formatToman(amount, _uiState.value.usePersianDigits)
                    showSnackbar("آستانه «$formatted» حذف شد.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar(isPendingCleanup = result.error is CryptoError.RecoveryPending)
                }
            }
        }
    }

    fun testSpendingAlertNotification() {
        val state = _uiState.value
        when (
            SpendingAlertNotifier.postTestNotification(
                context = appContext,
                currentMonthOutcome = if (state.financialMetricsAvailable) state.currentMonthOutcome else 0L,
                persianDigits = state.usePersianDigits
            )
        ) {
            is NotificationDispatchResult.Submitted -> {
                showSnackbar(appContext.getString(R.string.alerts_test_submitted))
            }
            is NotificationDispatchResult.PermissionDenied -> {
                showSnackbar(appContext.getString(R.string.alerts_permission_denied))
            }
            is NotificationDispatchResult.Failed -> {
                showSnackbar(appContext.getString(R.string.alerts_test_failed))
            }
        }
    }

    fun addBankSender(rawInput: String): String? {
        val snapshot = sensitiveSnapshotFlow.value
        if (snapshot.pendingKeyCleanup) {
            return appContext.getString(R.string.storage_reset_partial_cleanup_failed)
        }
        val existing = when (val state = snapshot.bankSenders) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                return appContext.getString(R.string.storage_error_save_failed)
            }
        }
        val trimmed = SmsParser.sanitizeInput(rawInput, SmsParser.MAX_SENDER_LENGTH).trim()
        if (trimmed.isEmpty()) {
            return "لطفاً شماره یا نام فرستنده پیامک را وارد کنید."
        }
        val normalized = SmsParser.normalizeSender(trimmed)
        if (!SmsParser.isValidSender(normalized)) {
            return "شماره یا نام فرستنده باید حداقل ۲ کاراکتر معتبر داشته باشد."
        }
        if (existing.any { SmsParser.normalizeSender(it).equals(normalized, ignoreCase = true) }) {
            return "این فرستنده قبلاً اضافه شده است."
        }
        val updated = existing + normalized
        viewModelScope.launch {
            when (val result = prefsRepository.saveBankSenders(updated)) {
                is PreferenceWriteResult.Success -> {
                    showSnackbar("فرستنده «$normalized» با موفقیت ذخیره شد.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar(isPendingCleanup = result.error is CryptoError.RecoveryPending)
                }
            }
        }
        return null
    }

    fun removeBankSender(sender: String) {
        val snapshot = sensitiveSnapshotFlow.value
        if (snapshot.pendingKeyCleanup) {
            showSaveFailureSnackbar(isPendingCleanup = true)
            return
        }
        val existing = when (val state = snapshot.bankSenders) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                showSaveFailureSnackbar()
                return
            }
        }
        val updated = existing.filterNot { it == sender }
        viewModelScope.launch {
            when (val result = prefsRepository.saveBankSenders(updated)) {
                is PreferenceWriteResult.Success -> {
                    showSnackbar("فرستنده «$sender» حذف شد.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar(isPendingCleanup = result.error is CryptoError.RecoveryPending)
                }
            }
        }
    }

    fun saveSmsPattern(pattern: SmsPattern, onSaved: () -> Unit = {}) {
        val snapshot = sensitiveSnapshotFlow.value
        if (snapshot.pendingKeyCleanup) {
            showSaveFailureSnackbar(isPendingCleanup = true)
            return
        }
        val current = when (val state = snapshot.smsPatterns) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                showSaveFailureSnackbar()
                return
            }
        }
        val exists = current.any { it.id == pattern.id }
        val updated = if (exists) {
            current.map { if (it.id == pattern.id) pattern else it }
        } else {
            listOf(pattern) + current
        }
        viewModelScope.launch {
            when (val result = prefsRepository.saveSmsPatterns(updated)) {
                is PreferenceWriteResult.Success -> {
                    showSnackbar("الگوی «${pattern.name}» ذخیره شد.")
                    onSaved()
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar(isPendingCleanup = result.error is CryptoError.RecoveryPending)
                }
            }
        }
    }

    fun togglePatternEnabled(patternId: String, enabled: Boolean) {
        val snapshot = sensitiveSnapshotFlow.value
        if (snapshot.pendingKeyCleanup) {
            showSaveFailureSnackbar(isPendingCleanup = true)
            return
        }
        val current = when (val state = snapshot.smsPatterns) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                showSaveFailureSnackbar()
                return
            }
        }
        val updated = current.map {
            if (it.id == patternId) it.copy(isEnabled = enabled) else it
        }
        viewModelScope.launch {
            val result = prefsRepository.saveSmsPatterns(updated)
            if (result is PreferenceWriteResult.Failure) {
                showSaveFailureSnackbar(isPendingCleanup = result.error is CryptoError.RecoveryPending)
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
        val snapshot = sensitiveSnapshotFlow.value
        if (snapshot.pendingKeyCleanup) {
            showSaveFailureSnackbar(isPendingCleanup = true)
            return
        }
        val current = when (val state = snapshot.smsPatterns) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                showSaveFailureSnackbar()
                return
            }
        }
        val target = current.firstOrNull { it.id == patternId } ?: return
        val updated = current.filterNot { it.id == patternId }
        viewModelScope.launch {
            when (val result = prefsRepository.saveSmsPatterns(updated)) {
                is PreferenceWriteResult.Success -> {
                    showSnackbar("الگوی «${target.name}» حذف شد.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar(isPendingCleanup = result.error is CryptoError.RecoveryPending)
                }
            }
        }
    }

    fun resetDefaultPatterns() {
        val snapshot = sensitiveSnapshotFlow.value
        if (snapshot.pendingKeyCleanup) {
            showSaveFailureSnackbar(isPendingCleanup = true)
            return
        }
        val current = when (val state = snapshot.smsPatterns) {
            is PreferenceReadState.Loaded -> state.value
            is PreferenceReadState.Missing -> state.defaultValue
            is PreferenceReadState.Unavailable -> {
                showSaveFailureSnackbar()
                return
            }
        }
        val customOnly = current.filter { !it.isBuiltIn }
        val restored = customOnly + DefaultSmsPatterns.allDefaults
        viewModelScope.launch {
            when (val result = prefsRepository.saveSmsPatterns(restored)) {
                is PreferenceWriteResult.Success -> {
                    showSnackbar("الگوهای پیش‌فرض بازگردانی شدند.")
                }
                is PreferenceWriteResult.Failure -> {
                    showSaveFailureSnackbar(isPendingCleanup = result.error is CryptoError.RecoveryPending)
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
            if (prefsRepository.setThemeMode(mode) is SettingWriteResult.Failure) {
                showSnackbar(appContext.getString(R.string.settings_save_failed))
            }
        }
    }

    fun setUsePersianDigits(enabled: Boolean) {
        viewModelScope.launch {
            if (prefsRepository.setUsePersianDigits(enabled) is SettingWriteResult.Failure) {
                showSnackbar(appContext.getString(R.string.settings_save_failed))
            }
        }
    }

    private fun showSaveFailureSnackbar(isPendingCleanup: Boolean = false) {
        val resId = if (isPendingCleanup) {
            R.string.storage_reset_partial_cleanup_failed
        } else {
            R.string.storage_error_save_failed
        }
        showSnackbar(appContext.getString(resId))
    }

    fun showSnackbar(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun consumeSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }
}
