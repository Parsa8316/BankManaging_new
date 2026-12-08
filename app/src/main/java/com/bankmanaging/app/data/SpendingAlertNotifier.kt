package com.bankmanaging.app.data

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.bankmanaging.app.MainActivity
import com.bankmanaging.app.R
import com.bankmanaging.app.ui.util.Formatters
import kotlinx.serialization.Serializable
import java.security.MessageDigest

/**
 * Explicit lifecycle states for spending-alert notification dispatch.
 *
 * Android's [NotificationManagerCompat.notify] returns [Unit] and does not confirm that a user
 * viewed or even saw the notification; therefore [SUBMITTED] strictly represents that the
 * notification request was accepted by Android's NotificationManager without a synchronous error.
 */
@Serializable
enum class AlertDispatchStatus {
    /** Persisted in encrypted storage before dispatch; awaiting submission to NotificationManager. */
    PENDING,

    /** Synchronous dispatch failed or lacked permission; kept encrypted so a later safe pass can retry. */
    RETRYABLE_FAILURE,

    /** Notification request was submitted to Android NotificationManager without a synchronous exception. */
    SUBMITTED
}

@Serializable
data class PendingAlertNotification(
    val monthKey: String,
    val thresholdToman: Long,
    val notificationId: Int,
    val status: AlertDispatchStatus = AlertDispatchStatus.PENDING,
    val attemptCount: Int = 0,
    val lastOutcomeToman: Long = 0L
)

data class SpendingAlertNotificationPayload(
    val notificationId: Int,
    val monthKey: String,
    val monthLabel: String,
    val thresholdToman: Long,
    val currentMonthOutcomeToman: Long,
    val persianDigits: Boolean
)

sealed interface NotificationDispatchResult {
    /**
     * [NotificationManagerCompat.notify] returned without throwing a synchronous exception.
     * Does not guarantee user visibility or interaction.
     */
    data object Submitted : NotificationDispatchResult

    /** Notification permission was missing at dispatch time. */
    data object PermissionDenied : NotificationDispatchResult

    /** Synchronous failure occurred while submitting the notification request. */
    data class Failed(val errorType: String) : NotificationDispatchResult
}

fun interface SpendingAlertNotificationDispatcher {
    fun dispatch(payload: SpendingAlertNotificationPayload): NotificationDispatchResult
}

class AndroidSpendingAlertDispatcher(
    private val context: Context
) : SpendingAlertNotificationDispatcher {
    override fun dispatch(payload: SpendingAlertNotificationPayload): NotificationDispatchResult {
        return SpendingAlertNotifier.dispatchSingleThresholdNotification(context, payload)
    }
}

data class PendingAlertDecision(
    val pendingToDispatch: List<PendingAlertNotification>,
    val activeSubmittedThresholds: Set<Long>,
    val requiresStateCleanup: Boolean
) {
    val newlyExceededThresholds: List<Long>
        get() = pendingToDispatch.map { it.thresholdToman }
}

object SpendingAlertNotifier {

    private const val CHANNEL_ID = "spending_alerts_channel"
    private const val GROUP_KEY = "com.bankmanaging.app.SPENDING_ALERTS"
    private const val TEST_NOTIFICATION_ID = 1999
    private const val MIN_THRESHOLD_NOTIFICATION_ID = 2000
    private const val NOTIFICATION_ID_SPAN = 2_000_000_000

    /**
     * Computes a deterministic, stable Android notification ID for a given `(monthKey, thresholdToman)`
     * pair so retries after failures or process interruptions replace/update the existing notification
     * in place rather than creating duplicate visible notification cards.
     */
    fun deterministicNotificationId(monthKey: String, thresholdToman: Long): Int {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$monthKey:$thresholdToman".toByteArray(Charsets.UTF_8))
        val positiveInt = ((digest[0].toInt() and 0x7F) shl 24) or
            ((digest[1].toInt() and 0xFF) shl 16) or
            ((digest[2].toInt() and 0xFF) shl 8) or
            (digest[3].toInt() and 0xFF)
        return MIN_THRESHOLD_NOTIFICATION_ID + (positiveInt % NOTIFICATION_ID_SPAN)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val existing = manager.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.alerts_channel_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.alerts_channel_desc)
                    enableVibration(true)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    /**
     * Pure deterministic evaluation of which thresholds for [currentMonthKey] require notification
     * dispatch (either newly exceeded or retained as [AlertDispatchStatus.PENDING] /
     * [AlertDispatchStatus.RETRYABLE_FAILURE] in [NotifiedAlertState.pendingOutbox]) given the live
     * validated [notifiedState].
     *
     * Used inside [PreferencesRepository.evaluateAndCommitSpendingAlerts] under the shared
     * process-wide mutex so deduplication, outbox persistence, and dispatch are atomic with respect
     * to recovery, settings updates, and concurrent SMS broadcasts.
     */
    fun computePendingAlertDecision(
        currentMonthOutcome: Long,
        currentMonthKey: String,
        alertsEnabled: Boolean,
        thresholds: List<Long>,
        notifiedState: NotifiedAlertState
    ): PendingAlertDecision {
        if (!alertsEnabled || thresholds.isEmpty()) {
            return PendingAlertDecision(
                pendingToDispatch = emptyList(),
                activeSubmittedThresholds = emptySet(),
                requiresStateCleanup = false
            )
        }

        val validThresholds = thresholds
            .filter { it > 0L }
            .distinct()
            .sorted()

        val activeSubmitted = if (notifiedState.monthKey == currentMonthKey) {
            notifiedState.notifiedThresholds
        } else {
            emptySet()
        }

        val existingPendingByThreshold = notifiedState.pendingOutbox
            .filter {
                it.monthKey == currentMonthKey &&
                    it.status != AlertDispatchStatus.SUBMITTED &&
                    it.thresholdToman !in activeSubmitted
            }
            .associateBy { it.thresholdToman }

        val pendingToDispatch = validThresholds
            .filter { threshold -> currentMonthOutcome > threshold && threshold !in activeSubmitted }
            .map { threshold ->
                val existing = existingPendingByThreshold[threshold]
                if (existing != null) {
                    existing.copy(
                        notificationId = deterministicNotificationId(currentMonthKey, threshold),
                        lastOutcomeToman = currentMonthOutcome
                    )
                } else {
                    PendingAlertNotification(
                        monthKey = currentMonthKey,
                        thresholdToman = threshold,
                        notificationId = deterministicNotificationId(currentMonthKey, threshold),
                        status = AlertDispatchStatus.PENDING,
                        attemptCount = 0,
                        lastOutcomeToman = currentMonthOutcome
                    )
                }
            }

        val monthRolledOverWithData = notifiedState.monthKey != currentMonthKey &&
            (notifiedState.notifiedThresholds.isNotEmpty() || notifiedState.pendingOutbox.isNotEmpty())
        val hasStaleOutboxEntries = notifiedState.pendingOutbox.any { existing ->
            pendingToDispatch.none {
                it.monthKey == existing.monthKey && it.thresholdToman == existing.thresholdToman
            }
        }

        return PendingAlertDecision(
            pendingToDispatch = pendingToDispatch,
            activeSubmittedThresholds = activeSubmitted,
            requiresStateCleanup = monthRolledOverWithData || hasStaleOutboxEntries
        )
    }

    /**
     * Submits a single privacy-hardened notification (`VISIBILITY_PRIVATE` with a generic public
     * lock-screen version so no financial amounts leak) to Android's [NotificationManagerCompat].
     *
     * Never silently swallows exceptions; returns an explicit [NotificationDispatchResult].
     */
    @SuppressLint("MissingPermission")
    fun dispatchSingleThresholdNotification(
        context: Context,
        payload: SpendingAlertNotificationPayload
    ): NotificationDispatchResult {
        if (!hasNotificationPermission(context)) {
            return NotificationDispatchResult.PermissionDenied
        }

        return try {
            ensureChannel(context)
            val manager = NotificationManagerCompat.from(context)
            val openAppIntent = createOpenAppPendingIntent(context)
            val formattedOutcome = Formatters.formatToman(payload.currentMonthOutcomeToman, payload.persianDigits)
            val formattedThreshold = Formatters.formatToman(payload.thresholdToman, payload.persianDigits)
            val publicNotification = buildPublicNotification(
                context = context,
                title = context.getString(R.string.alerts_public_notification_title),
                body = context.getString(R.string.alerts_public_notification_body),
                openAppIntent = openAppIntent
            )
            val privateBody = context.getString(
                R.string.alerts_notification_body,
                payload.monthLabel,
                formattedOutcome,
                formattedThreshold
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_alert)
                .setContentTitle(context.getString(R.string.alerts_notification_title))
                .setContentText(privateBody)
                .setStyle(NotificationCompat.BigTextStyle().bigText(privateBody))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification)
                .setAutoCancel(true)
                .setGroup(GROUP_KEY)
                .setContentIntent(openAppIntent)
                .build()

            manager.notify(payload.notificationId, notification)
            NotificationDispatchResult.Submitted
        } catch (_: SecurityException) {
            NotificationDispatchResult.PermissionDenied
        } catch (e: RuntimeException) {
            NotificationDispatchResult.Failed(e::class.java.simpleName)
        }
    }

    @SuppressLint("MissingPermission")
    fun postTestNotification(
        context: Context,
        currentMonthOutcome: Long,
        persianDigits: Boolean
    ): NotificationDispatchResult {
        if (!hasNotificationPermission(context)) {
            return NotificationDispatchResult.PermissionDenied
        }

        return try {
            ensureChannel(context)
            val openAppIntent = createOpenAppPendingIntent(context)
            val publicNotification = buildPublicNotification(
                context = context,
                title = context.getString(R.string.alerts_public_notification_title),
                body = context.getString(R.string.alerts_public_test_notification_body),
                openAppIntent = openAppIntent
            )
            val privateBody = context.getString(
                R.string.alerts_test_notification_body,
                Formatters.formatToman(currentMonthOutcome, persianDigits)
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_alert)
                .setContentTitle(context.getString(R.string.alerts_test_notification_title))
                .setContentText(privateBody)
                .setStyle(NotificationCompat.BigTextStyle().bigText(privateBody))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent)
                .build()

            NotificationManagerCompat.from(context).notify(TEST_NOTIFICATION_ID, notification)
            NotificationDispatchResult.Submitted
        } catch (_: SecurityException) {
            NotificationDispatchResult.PermissionDenied
        } catch (e: RuntimeException) {
            NotificationDispatchResult.Failed(e::class.java.simpleName)
        }
    }

    private fun buildPublicNotification(
        context: Context,
        title: String,
        body: String,
        openAppIntent: PendingIntent
    ): Notification {
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .build()
    }

    private fun createOpenAppPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
