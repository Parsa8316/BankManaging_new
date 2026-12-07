package com.bankmanaging.app.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.bankmanaging.app.model.PersianDate
import com.bankmanaging.app.model.TransactionKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.abs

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

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                runCatching {
                    val prefsRepository = PreferencesRepository(appContext)
                    val migrationResult = prefsRepository.migrateLegacySensitivePrefsIfNeeded()
                    // Continue reading only if legacy preferences remain readable and no key cleanup is pending.
                    if (migrationResult is MigrationResult.Failed &&
                        (migrationResult.isStorageError ||
                            migrationResult.failedKeys.values.any { it is CryptoError.RecoveryPending })
                    ) {
                        return@runCatching
                    }

                    val snapshot = when (val snapshotResult = prefsRepository.getBackgroundAlertSnapshot()) {
                        is BackgroundAlertSnapshotResult.Ready -> snapshotResult.snapshot
                        is BackgroundAlertSnapshotResult.Unavailable -> return@runCatching
                    }
                    if (!snapshot.alertsEnabled || snapshot.thresholds.isEmpty()) return@runCatching
                    if (!SpendingAlertNotifier.hasNotificationPermission(appContext)) return@runCatching

                    val patternSenders = snapshot.smsPatterns
                        .filter { it.isEnabled && !it.isBuiltIn }
                        .flatMap { it.senderKeywords }
                    val effectiveSenders = (snapshot.bankSenders + patternSenders)
                        .map { SmsParser.sanitizeInput(it, SmsParser.MAX_SENDER_LENGTH).trim() }
                        .filter { SmsParser.isValidSender(it) }
                        .distinct()
                    if (effectiveSenders.isEmpty()) return@runCatching

                    val matchingIncoming = grouped.entries.filter { (address, _) ->
                        effectiveSenders.any { sender -> SmsParser.senderMatches(address, sender) }
                    }
                    if (matchingIncoming.isEmpty()) return@runCatching

                    val smsRepository = SmsRepository(appContext)
                    val inboxTransactions = smsRepository.readBankTransactions(
                        senders = snapshot.bankSenders,
                        patterns = snapshot.smsPatterns
                    )

                    val incomingParsed = matchingIncoming.mapIndexed { idx, (address, pair) ->
                        SmsParser.parseMessage(
                            id = -1000L - idx,
                            rawMessage = pair.first.toString(),
                            senderAddress = address,
                            timestampMillis = pair.second,
                            patterns = snapshot.smsPatterns
                        )
                    }

                    // Merge incoming SMS if it hasn't been committed to the system SMS inbox yet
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

                    val (monthStart, monthEnd) = PersianDate.currentMonthRange()
                    val today = PersianDate.today()
                    var currentMonthOutcome = 0L
                    for (tx in combined) {
                        if (tx.id in snapshot.ignoredTransactionIds) continue
                        if (tx.kind != TransactionKind.OUTCOME) continue
                        if (tx.persianDate < monthStart || tx.persianDate > monthEnd) continue
                        currentMonthOutcome = SmsParser.safeAdd(currentMonthOutcome, tx.amountToman)
                    }

                    val updatedNotified = SpendingAlertNotifier.evaluateAndNotify(
                        context = appContext,
                        currentMonthOutcome = currentMonthOutcome,
                        monthLabel = today.formatMonthYear(snapshot.usePersianDigits),
                        currentMonthKey = today.yearMonthKey(),
                        alertsEnabled = snapshot.alertsEnabled,
                        thresholds = snapshot.thresholds,
                        notifiedState = snapshot.notifiedState,
                        persianDigits = snapshot.usePersianDigits
                    )

                    if (updatedNotified != null) {
                        val writeResult = prefsRepository.saveNotifiedAlertState(
                            monthKey = updatedNotified.monthKey,
                            notifiedThresholds = updatedNotified.notifiedThresholds
                        )
                        if (writeResult is PreferenceWriteResult.Failure) {
                            // Fail safely without crashing or pretending state was saved.
                            return@runCatching
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
