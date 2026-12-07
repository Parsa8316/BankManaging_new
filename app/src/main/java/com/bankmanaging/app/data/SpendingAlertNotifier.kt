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

data class PendingAlertDecision(
    val newlyExceededThresholds: List<Long>,
    val updatedNotifiedState: NotifiedAlertState?
)

object SpendingAlertNotifier {

    private const val CHANNEL_ID = "spending_alerts_channel"
    private const val GROUP_KEY = "com.bankmanaging.app.SPENDING_ALERTS"
    private const val TEST_NOTIFICATION_ID = 1999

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
     * Pure deterministic evaluation of which thresholds newly exceeded [currentMonthOutcome]
     * for [currentMonthKey] given the live [notifiedState].
     *
     * Used inside [PreferencesRepository.evaluateAndCommitSpendingAlerts] under the shared
     * process-wide mutex so deduplication and persistence are atomic with respect to recovery
     * and concurrent broadcasts.
     */
    fun computePendingAlertDecision(
        currentMonthOutcome: Long,
        currentMonthKey: String,
        alertsEnabled: Boolean,
        thresholds: List<Long>,
        notifiedState: NotifiedAlertState
    ): PendingAlertDecision {
        if (!alertsEnabled || thresholds.isEmpty()) {
            return PendingAlertDecision(emptyList(), null)
        }

        val activeNotified = if (notifiedState.monthKey == currentMonthKey) {
            notifiedState.notifiedThresholds
        } else {
            emptySet()
        }

        val newlyExceeded = thresholds
            .filter { it > 0L }
            .distinct()
            .sorted()
            .filter { threshold -> currentMonthOutcome > threshold && threshold !in activeNotified }

        if (newlyExceeded.isEmpty()) {
            val rolloverUpdate = if (
                notifiedState.monthKey != currentMonthKey &&
                notifiedState.notifiedThresholds.isNotEmpty()
            ) {
                NotifiedAlertState(currentMonthKey, emptySet())
            } else {
                null
            }
            return PendingAlertDecision(emptyList(), rolloverUpdate)
        }

        return PendingAlertDecision(
            newlyExceededThresholds = newlyExceeded,
            updatedNotifiedState = NotifiedAlertState(
                monthKey = currentMonthKey,
                notifiedThresholds = activeNotified + newlyExceeded
            )
        )
    }

    /**
     * Posts privacy-hardened notifications (VISIBILITY_PRIVATE with a generic public lock-screen
     * version so no financial amounts leak) for the already-validated [newlyExceededThresholds].
     */
    @SuppressLint("MissingPermission")
    fun postThresholdNotifications(
        context: Context,
        newlyExceededThresholds: List<Long>,
        currentMonthOutcome: Long,
        monthLabel: String,
        persianDigits: Boolean
    ) {
        if (newlyExceededThresholds.isEmpty()) return
        if (!hasNotificationPermission(context)) return

        ensureChannel(context)
        val manager = NotificationManagerCompat.from(context)
        val openAppIntent = createOpenAppPendingIntent(context)
        val formattedOutcome = Formatters.formatToman(currentMonthOutcome, persianDigits)
        val publicNotification = buildPublicNotification(
            context = context,
            title = context.getString(R.string.alerts_public_notification_title),
            body = context.getString(R.string.alerts_public_notification_body),
            openAppIntent = openAppIntent
        )

        for (threshold in newlyExceededThresholds) {
            val formattedThreshold = Formatters.formatToman(threshold, persianDigits)
            val privateBody = context.getString(
                R.string.alerts_notification_body,
                monthLabel,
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

            val notifId = 2000 + (threshold.hashCode() and 0x0FFF)
            runCatching { manager.notify(notifId, notification) }
        }
    }

    /**
     * Convenience wrapper that evaluates and posts notifications directly.
     * Callers operating alongside encrypted preferences and recovery MUST coordinate via
     * [PreferencesRepository.evaluateAndCommitSpendingAlerts].
     */
    @SuppressLint("MissingPermission")
    fun evaluateAndNotify(
        context: Context,
        currentMonthOutcome: Long,
        monthLabel: String,
        currentMonthKey: String,
        alertsEnabled: Boolean,
        thresholds: List<Long>,
        notifiedState: NotifiedAlertState,
        persianDigits: Boolean
    ): NotifiedAlertState? {
        if (!alertsEnabled || thresholds.isEmpty()) return null
        if (!hasNotificationPermission(context)) return null

        val decision = computePendingAlertDecision(
            currentMonthOutcome = currentMonthOutcome,
            currentMonthKey = currentMonthKey,
            alertsEnabled = alertsEnabled,
            thresholds = thresholds,
            notifiedState = notifiedState
        )
        if (decision.newlyExceededThresholds.isNotEmpty()) {
            postThresholdNotifications(
                context = context,
                newlyExceededThresholds = decision.newlyExceededThresholds,
                currentMonthOutcome = currentMonthOutcome,
                monthLabel = monthLabel,
                persianDigits = persianDigits
            )
        }
        return decision.updatedNotifiedState
    }

    @SuppressLint("MissingPermission")
    fun postTestNotification(
        context: Context,
        currentMonthOutcome: Long,
        persianDigits: Boolean
    ): Boolean {
        if (!hasNotificationPermission(context)) return false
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

        return runCatching {
            NotificationManagerCompat.from(context).notify(TEST_NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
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
