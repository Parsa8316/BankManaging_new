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

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        // Group multipart SMS messages by sender address
        val grouped = linkedMapOf<String, Pair<StringBuilder, Long>>()
        for (sms in messages) {
            val address = sms.displayOriginatingAddress.orEmpty()
            val body = sms.messageBody.orEmpty()
            val timestamp = sms.timestampMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
            if (address.isBlank() || body.isBlank()) continue
            val existing = grouped[address]
            if (existing == null) {
                grouped[address] = StringBuilder(body) to timestamp
            } else {
                existing.first.append(body)
            }
        }
        if (grouped.isEmpty()) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val prefsRepository = PreferencesRepository(appContext)
                val snapshot = prefsRepository.getBackgroundAlertSnapshot()
                if (!snapshot.alertsEnabled || snapshot.thresholds.isEmpty()) return@launch
                if (!SpendingAlertNotifier.hasNotificationPermission(appContext)) return@launch

                val patternSenders = snapshot.smsPatterns
                    .filter { it.isEnabled && !it.isBuiltIn }
                    .flatMap { it.senderKeywords }
                val effectiveSenders = (snapshot.bankSenders + patternSenders)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                if (effectiveSenders.isEmpty()) return@launch

                val matchingIncoming = grouped.entries.filter { (address, _) ->
                    effectiveSenders.any { sender -> SmsParser.senderMatches(address, sender) }
                }
                if (matchingIncoming.isEmpty()) return@launch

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
                val currentMonthOutcome = combined
                    .asSequence()
                    .filter { it.id !in snapshot.ignoredTransactionIds }
                    .filter { it.kind == TransactionKind.OUTCOME }
                    .filter { it.persianDate >= monthStart && it.persianDate <= monthEnd }
                    .sumOf { it.amountToman }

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
                    prefsRepository.saveNotifiedAlertState(
                        monthKey = updatedNotified.monthKey,
                        notifiedThresholds = updatedNotified.notifiedThresholds
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
