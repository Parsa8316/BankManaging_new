package com.bankmanaging.app.data

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.bankmanaging.app.model.BankTransaction
import com.bankmanaging.app.model.SmsPattern
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface SmsReadResult {
    data class Success(val transactions: List<BankTransaction>) : SmsReadResult
    data object PermissionDenied : SmsReadResult
    data object Error : SmsReadResult
}

internal interface SmsInboxRow {
    val id: Long
    val address: String
    val timestampMillis: Long

    /**
     * Lazily reads the SMS message body. Must ONLY be invoked after [address] passes
     * the effective bank sender allowlist check.
     */
    fun readBody(): String
}

internal fun interface SmsInboxSource {
    fun queryInbox(onRow: (SmsInboxRow) -> Unit)
}

private class AndroidSmsInboxSource(
    private val contentResolver: ContentResolver
) : SmsInboxSource {

    override fun queryInbox(onRow: (SmsInboxRow) -> Unit) {
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE
        )
        contentResolver.query(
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
            var rowIndex = 0L

            while (cursor.moveToNext()) {
                val fallbackId = rowIndex++
                val row = object : SmsInboxRow {
                    override val id: Long
                        get() = if (idIdx >= 0) cursor.getLong(idIdx) else fallbackId
                    override val address: String
                        get() = if (addressIdx >= 0) cursor.getString(addressIdx).orEmpty() else ""
                    override val timestampMillis: Long
                        get() = if (dateIdx >= 0) cursor.getLong(dateIdx) else System.currentTimeMillis()

                    override fun readBody(): String {
                        return if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else ""
                    }
                }
                onRow(row)
            }
        }
    }
}

/**
 * Local-only SMS reader that strictly filters the Android SMS Inbox against the effective
 * bank sender allowlist (explicit user senders + enabled built-in and custom pattern senders).
 *
 * Privacy safeguards:
 * - Returns immediately without querying the ContentResolver if permission is missing or if
 *   no allowlisted senders exist.
 * - Inspects only the sender address first and never reads SMS body columns for non-matching senders.
 * - Parses matched bank SMS directly into in-memory [BankTransaction] records without retaining
 *   intermediate raw SMS lists or persisting raw SMS messages to disk.
 * - Never logs SMS bodies, phone numbers, account identifiers, or amounts.
 */
class SmsRepository internal constructor(
    private val permissionChecker: () -> Boolean,
    private val inboxSource: SmsInboxSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    constructor(context: Context) : this(
        permissionChecker = {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_SMS
            ) == PackageManager.PERMISSION_GRANTED
        },
        inboxSource = AndroidSmsInboxSource(context.contentResolver),
        ioDispatcher = Dispatchers.IO
    )

    fun hasSmsPermission(): Boolean = permissionChecker()

    suspend fun readBankTransactions(
        senders: List<String>,
        patterns: List<SmsPattern>
    ): List<BankTransaction> {
        return when (val result = readBankTransactionsResult(senders, patterns)) {
            is SmsReadResult.Success -> result.transactions
            is SmsReadResult.PermissionDenied,
            is SmsReadResult.Error -> emptyList()
        }
    }

    suspend fun readBankTransactionsResult(
        senders: List<String>,
        patterns: List<SmsPattern>
    ): SmsReadResult = withContext(ioDispatcher) {
        if (!hasSmsPermission()) return@withContext SmsReadResult.PermissionDenied

        val effectiveSenders = SmsParser.buildEffectiveSenders(
            userSenders = senders,
            patterns = patterns
        )
        if (effectiveSenders.isEmpty()) return@withContext SmsReadResult.Success(emptyList())

        val transactions = mutableListOf<BankTransaction>()

        try {
            inboxSource.queryInbox { row ->
                val address = SmsParser.sanitizeInput(row.address, SmsParser.MAX_SENDER_LENGTH).trim()
                // Never read the SMS body column unless the sender matches the effective bank allowlist
                if (!SmsParser.isSenderAllowed(address, effectiveSenders)) {
                    return@queryInbox
                }

                val rawBody = row.readBody()
                val body = SmsParser.sanitizeInput(rawBody, SmsParser.MAX_SMS_LENGTH)
                if (body.isNotBlank()) {
                    transactions.add(
                        SmsParser.parseMessage(
                            id = row.id,
                            rawMessage = body,
                            senderAddress = address,
                            timestampMillis = row.timestampMillis,
                            patterns = patterns
                        )
                    )
                }
            }
        } catch (_: SecurityException) {
            // Permission may have been revoked mid-query; fail safely without logging SMS content.
            return@withContext SmsReadResult.PermissionDenied
        } catch (_: RuntimeException) {
            // Malformed cursor row or content provider error; fail safely without crashing or logging.
            return@withContext SmsReadResult.Error
        }

        SmsReadResult.Success(transactions)
    }
}
