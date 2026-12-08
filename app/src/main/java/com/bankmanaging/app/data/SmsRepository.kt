package com.bankmanaging.app.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.bankmanaging.app.model.BankTransaction
import com.bankmanaging.app.model.SmsPattern
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Local-only SMS reader that strictly filters the Android SMS Inbox against the user-configured
 * bank sender allowlist.
 *
 * Privacy safeguards:
 * - Returns immediately without querying the ContentResolver if no allowlisted senders exist.
 * - Inspects only the sender address first and never reads SMS body columns for non-matching senders.
 * - Parses matched bank SMS directly into in-memory [BankTransaction] records without retaining
 *   intermediate raw SMS lists or persisting raw SMS messages to disk.
 * - Never logs SMS bodies, phone numbers, account identifiers, or amounts.
 */
class SmsRepository(private val context: Context) {

    fun hasSmsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED
    }

    suspend fun readBankTransactions(
        senders: List<String>,
        patterns: List<SmsPattern>
    ): List<BankTransaction> = withContext(Dispatchers.IO) {
        if (!hasSmsPermission()) return@withContext emptyList()

        // Collect all active sender filters: explicit user senders + senders defined on enabled custom patterns
        val patternSenders = patterns
            .filter { it.isEnabled && !it.isBuiltIn }
            .flatMap { it.senderKeywords }
        val effectiveSenders = (senders + patternSenders)
            .map { SmsParser.sanitizeInput(it, SmsParser.MAX_SENDER_LENGTH).trim() }
            .filter { SmsParser.isValidSender(it) }
            .distinct()

        if (effectiveSenders.isEmpty()) return@withContext emptyList()

        val transactions = mutableListOf<BankTransaction>()
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE
        )

        try {
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                projection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(Telephony.Sms._ID)
                val addressIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
                val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)

                while (cursor.moveToNext()) {
                    val rawAddress = if (addressIdx >= 0) cursor.getString(addressIdx).orEmpty() else ""
                    val address = SmsParser.sanitizeInput(rawAddress, SmsParser.MAX_SENDER_LENGTH).trim()
                    if (!SmsParser.isValidSender(address)) continue

                    // Never read the SMS body column unless the sender matches the user's bank allowlist
                    if (!effectiveSenders.any { sender -> SmsParser.senderMatches(address, sender) }) {
                        continue
                    }

                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else transactions.size.toLong()
                    val rawBody = if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else ""
                    val body = SmsParser.sanitizeInput(rawBody, SmsParser.MAX_SMS_LENGTH)
                    val timestamp = if (dateIdx >= 0) cursor.getLong(dateIdx) else System.currentTimeMillis()
                    if (body.isNotBlank()) {
                        transactions.add(
                            SmsParser.parseMessage(
                                id = id,
                                rawMessage = body,
                                senderAddress = address,
                                timestampMillis = timestamp,
                                patterns = patterns
                            )
                        )
                    }
                }
            }
        } catch (_: SecurityException) {
            // Permission may have been revoked mid-query; return safely without logging SMS content.
            return@withContext emptyList()
        } catch (_: RuntimeException) {
            // Malformed cursor row or content provider error; fail safely without crashing or logging.
        }

        transactions
    }
}
