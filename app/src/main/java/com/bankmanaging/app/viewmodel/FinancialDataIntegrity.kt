package com.bankmanaging.app.viewmodel

import com.bankmanaging.app.data.CryptoError
import com.bankmanaging.app.data.NotifiedAlertState
import com.bankmanaging.app.data.PreferenceReadState
import com.bankmanaging.app.data.SensitivePreferenceKey
import com.bankmanaging.app.data.SensitivePreferencesSnapshot
import com.bankmanaging.app.model.SmsPattern
import com.bankmanaging.app.model.TransactionFilter

/**
 * Pure decision logic enforcing financial data integrity when encrypted preferences are
 * Missing, Loaded, or Unavailable. Operates on an atomic [SensitivePreferencesSnapshot]
 * so all sensitive preference domains and [SensitivePreferencesSnapshot.pendingKeyCleanup]
 * are evaluated from the exact same DataStore emission.
 */
object FinancialDataIntegrity {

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
}
