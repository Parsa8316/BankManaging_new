package com.bankmanaging.app.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.bankmanaging.app.model.BankTransaction
import com.bankmanaging.app.model.PersianDate
import com.bankmanaging.app.model.SmsPattern
import com.bankmanaging.app.model.TransactionKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.abs

internal data class IncomingSmsMessage(
    val senderAddress: String,
    val body: String,
    val timestampMillis: Long
)

/**
 * Concurrency-safe coordinator for background SMS spending-alert evaluation.
 *
 * 1. Runs legacy migration and reads a preliminary [BackgroundAlertSnapshot] (with its
 *    monotonic `configRevision`) under the repository's shared mutex.
 * 2. Performs expensive inbox reading and SMS parsing completely OUTSIDE the shared mutex.
 * 3. Revalidates live configuration, commits updated deduplication history, and dispatches
 *    notifications atomically inside [PreferencesRepository.evaluateAndCommitSpendingAlerts].
 *    If recovery or any sensitive settings change occurred during step 2, step 3 fails closed
 *    without posting stale notifications or overwriting history.
 */
internal object BackgroundAlertProcessor {

    suspend fun processIncomingMessages(
        incomingMessages: List<IncomingSmsMessage>,
        prefsRepository: PreferencesRepository,
        readInboxTransactions: suspend (senders: List<String>, patterns: List<SmsPattern>) -> List<BankTransaction>,
        canPostNotifications: () -> Boolean,
        postNotifications: (newlyExceededThresholds: List<Long>, liveSnapshot: BackgroundAlertSnapshot, currentMonthOutcome: Long, today: PersianDate) -> Unit,
        todayProvider: () -> PersianDate = { PersianDate.today() },
        monthRangeProvider: () -> Pair<PersianDate, PersianDate> = { PersianDate.currentMonthRange() }
    ): AlertCommitResult {
        if (incomingMessages.isEmpty()) return AlertCommitResult.NoOp

        val migrationResult = prefsRepository.migrateLegacySensitivePrefsIfNeeded()
        if (migrationResult is MigrationResult.Failed) {
            if (migrationResult.failedKeys.values.any { it is CryptoError.RecoveryPending }) {
                return AlertCommitResult.AbortedPendingKeyCleanup
            }
            if (migrationResult.isStorageError) {
                return AlertCommitResult.AbortedUnavailable(emptyMap())
            }
        }

        val preliminarySnapshot = when (val snapshotResult = prefsRepository.getBackgroundAlertSnapshot()) {
            is BackgroundAlertSnapshotResult.Ready -> snapshotResult.snapshot
            is BackgroundAlertSnapshotResult.Unavailable -> {
                val isPending = snapshotResult.unavailableKeys.values.any { it is CryptoError.RecoveryPending }
                return if (isPending) {
                    AlertCommitResult.AbortedPendingKeyCleanup
                } else {
                    AlertCommitResult.AbortedUnavailable(snapshotResult.unavailableKeys)
                }
            }
        }

        if (!preliminarySnapshot.alertsEnabled || preliminarySnapshot.thresholds.isEmpty()) {
            return AlertCommitResult.Disabled
        }
        if (!canPostNotifications()) {
            return AlertCommitResult.NoOp
        }

        val patternSenders = preliminarySnapshot.smsPatterns
            .filter { it.isEnabled && !it.isBuiltIn }
            .flatMap { it.senderKeywords }
        val effectiveSenders = (preliminarySnapshot.bankSenders + patternSenders)
            .map { SmsParser.sanitizeInput(it, SmsParser.MAX_SENDER_LENGTH).trim() }
            .filter { SmsParser.isValidSender(it) }
            .distinct()
        if (effectiveSenders.isEmpty()) return AlertCommitResult.NoOp

        val matchingIncoming = incomingMessages.filter { incoming ->
            effectiveSenders.any { sender -> SmsParser.senderMatches(incoming.senderAddress, sender) }
        }
        if (matchingIncoming.isEmpty()) return AlertCommitResult.NoOp

        // Expensive SMS inbox read and parsing run OUTSIDE SharedSensitiveStorageMutex
        val inboxTransactions = readInboxTransactions(
            preliminarySnapshot.bankSenders,
            preliminarySnapshot.smsPatterns
        )

        val incomingParsed = matchingIncoming.mapIndexed { idx, incoming ->
            SmsParser.parseMessage(
                id = -1000L - idx,
                rawMessage = incoming.body,
                senderAddress = incoming.senderAddress,
                timestampMillis = incoming.timestampMillis,
                patterns = preliminarySnapshot.smsPatterns
            )
        }

        // Merge incoming SMS if it has not been committed to the system SMS inbox yet
        val combined = inboxTransactions.toMutableList()
        for (tx in incomingParsed) {
            val alreadyInInbox = inboxTransactions.any { existing ->
                existing.rawMessage.trim() == tx.rawMessage.trim() &&
                    abs(existing.timestampMillis - tx.timestampMillis) < 30_000L
            }
            if (!alreadyInInbox) {
                combined.add(tx)
            }
        }

        val (monthStart, monthEnd) = monthRangeProvider()
        val today = todayProvider()
        var currentMonthOutcome = 0L
        for (tx in combined) {
            if (tx.id in preliminarySnapshot.ignoredTransactionIds) continue
            if (tx.kind != TransactionKind.OUTCOME) continue
            if (tx.persianDate < monthStart || tx.persianDate > monthEnd) continue
            currentMonthOutcome = SmsParser.safeAdd(currentMonthOutcome, tx.amountToman)
        }

        // Revalidate configuration, persist history, and dispatch notifications atomically
        return prefsRepository.evaluateAndCommitSpendingAlerts(
            expectedConfigRevision = preliminarySnapshot.configRevision,
            currentMonthOutcome = currentMonthOutcome,
            currentMonthKey = today.yearMonthKey(),
            canPostNotifications = canPostNotifications,
            postNotifications = { newlyExceeded, liveSnapshot ->
                postNotifications(newlyExceeded, liveSnapshot, currentMonthOutcome, today)
            }
        )
    }
}

class SmsAlertReceiver : BroadcastReceiver() {

    companion object {
        private const val MAX_SENDERS_PER_BROADCAST = 20
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (_: RuntimeException) {
            return
        }
        if (messages.isNullOrEmpty()) return

        // Group multipart SMS messages by validated sender address with bounded body length
        val grouped = linkedMapOf<String, Pair<StringBuilder, Long>>()
        for (sms in messages) {
            val rawAddress = sms?.displayOriginatingAddress.orEmpty()
            val address = SmsParser.sanitizeInput(rawAddress, SmsParser.MAX_SENDER_LENGTH).trim()
            val bodyPart = sms?.messageBody.orEmpty()
            val timestamp = sms?.timestampMillis?.takeIf { it > 0L } ?: System.currentTimeMillis()
            if (!SmsParser.isValidSender(address) || bodyPart.isBlank()) continue

            val existing = grouped[address]
            if (existing == null) {
                if (grouped.size >= MAX_SENDERS_PER_BROADCAST) continue
                val boundedInitial = SmsParser.sanitizeInput(bodyPart, SmsParser.MAX_SMS_LENGTH)
                grouped[address] = StringBuilder(boundedInitial) to timestamp
            } else {
                val remaining = SmsParser.MAX_SMS_LENGTH - existing.first.length
                if (remaining > 0) {
                    existing.first.append(SmsParser.sanitizeInput(bodyPart, remaining))
                }
            }
        }
        if (grouped.isEmpty()) return

        val incomingList = grouped.entries.map { (address, pair) ->
            IncomingSmsMessage(
                senderAddress = address,
                body = pair.first.toString(),
                timestampMillis = pair.second
            )
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                runCatching {
                    val prefsRepository = PreferencesRepository(appContext)
                    val smsRepository = SmsRepository(appContext)
                    BackgroundAlertProcessor.processIncomingMessages(
                        incomingMessages = incomingList,
                        prefsRepository = prefsRepository,
                        readInboxTransactions = { senders, patterns ->
                            smsRepository.readBankTransactions(senders = senders, patterns = patterns)
                        },
                        canPostNotifications = {
                            SpendingAlertNotifier.hasNotificationPermission(appContext)
                        },
                        postNotifications = { newlyExceeded, liveSnapshot, currentMonthOutcome, today ->
                            SpendingAlertNotifier.postThresholdNotifications(
                                context = appContext,
                                newlyExceededThresholds = newlyExceeded,
                                currentMonthOutcome = currentMonthOutcome,
                                monthLabel = today.formatMonthYear(liveSnapshot.usePersianDigits),
                                persianDigits = liveSnapshot.usePersianDigits
                            )
                        }
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
