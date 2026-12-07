package com.bankmanaging.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.rounded.Lock
import com.bankmanaging.app.BuildConfig
import com.bankmanaging.app.R
import com.bankmanaging.app.data.SensitivePreferenceKey
import com.bankmanaging.app.data.ThemeMode
import com.bankmanaging.app.model.CurrencyUnit
import com.bankmanaging.app.model.ExtractionMode
import com.bankmanaging.app.model.PersianDate
import com.bankmanaging.app.model.SmsPattern
import com.bankmanaging.app.ui.theme.LocalFinancialColors
import com.bankmanaging.app.ui.util.Formatters
import com.bankmanaging.app.ui.util.ThousandsSeparatorVisualTransformation
import com.bankmanaging.app.viewmodel.BankUiState
import com.bankmanaging.app.viewmodel.SensitiveStorageStatus

private val ThresholdPresets = listOf(
    5_000_000L,
    10_000_000L,
    20_000_000L,
    50_000_000L
)

@Composable
fun SettingsScreen(
    uiState: BankUiState,
    onAddSender: (String) -> String?,
    onDeleteSender: (String) -> Unit,
    onTogglePattern: (String, Boolean) -> Unit,
    onAddNewPattern: () -> Unit,
    onEditPattern: (String) -> Unit,
    onDuplicatePattern: (SmsPattern) -> Unit,
    onDeletePattern: (String) -> Unit,
    onResetDefaultPatterns: () -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onPersianDigitsChange: (Boolean) -> Unit,
    onSpendingAlertsToggle: (Boolean) -> Unit,
    onAddSpendingThreshold: (String) -> String?,
    onRemoveSpendingThreshold: (Long) -> Unit,
    onTestSpendingAlert: () -> Unit,
    onRetryStorageRecovery: () -> Unit = {},
    onRetryPendingKeyCleanup: () -> Unit = {},
    onResetLockedStorage: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var senderInput by remember { mutableStateOf("") }
    var senderError by remember { mutableStateOf<String?>(null) }
    var senderPendingDelete by remember { mutableStateOf<String?>(null) }
    var patternPendingDelete by remember { mutableStateOf<SmsPattern?>(null) }
    var showResetLockedDialog by remember { mutableStateOf(false) }

    val pendingCleanup = uiState.storageStatus.pendingKeyCleanup
    val sendersUnavailable = pendingCleanup ||
        SensitivePreferenceKey.BANK_SENDERS in uiState.storageStatus.unavailableKeys
    val patternsUnavailable = pendingCleanup ||
        SensitivePreferenceKey.SMS_PATTERNS in uiState.storageStatus.unavailableKeys
    val thresholdsUnavailable = pendingCleanup ||
        SensitivePreferenceKey.SPENDING_ALERT_THRESHOLDS in uiState.storageStatus.unavailableKeys

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "title") {
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            if (uiState.storageStatus.hasAnyIssue) {
                item(key = "storage_status_card") {
                    SettingsStorageErrorCard(
                        status = uiState.storageStatus,
                        onRetry = onRetryStorageRecovery,
                        onRetryPendingKeyCleanup = onRetryPendingKeyCleanup,
                        onRequestReset = { showResetLockedDialog = true }
                    )
                }
            }

            item(key = "segmented_tabs") {
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    SegmentedButton(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        modifier = Modifier.testTag("settings_tab_senders")
                    ) {
                        Text(stringResource(R.string.settings_tab_senders))
                    }
                    SegmentedButton(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        modifier = Modifier.testTag("settings_tab_patterns")
                    ) {
                        Text(stringResource(R.string.settings_tab_patterns))
                    }
                }
            }

            if (selectedTab == 0) {
                item(key = "add_sender_card") {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 1.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = senderInput,
                                onValueChange = {
                                    senderInput = it
                                    senderError = null
                                },
                                label = { Text(stringResource(R.string.settings_sender_hint)) },
                                isError = senderError != null,
                                supportingText = senderError?.let { err -> { Text(err) } },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("settings_sender_input")
                            )
                            Button(
                                onClick = {
                                    val error = onAddSender(senderInput)
                                    if (error == null) {
                                        senderInput = ""
                                    } else {
                                        senderError = error
                                    }
                                },
                                enabled = !sendersUnavailable,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("settings_add_sender_button")
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.settings_add_sender), fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                if (sendersUnavailable) {
                    item(key = "senders_locked") {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.storage_error_senders_locked),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(18.dp)
                            )
                        }
                    }
                } else if (uiState.bankSenders.isEmpty()) {
                    item(key = "empty_senders") {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.settings_senders_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(18.dp)
                            )
                        }
                    }
                } else {
                    items(uiState.bankSenders, key = { "sender_$it" }) { sender ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surface,
                            tonalElevation = 1.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Sms,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                Text(
                                    text = sender,
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = { senderPendingDelete = sender },
                                    modifier = Modifier.testTag("delete_sender_$sender")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = stringResource(R.string.patterns_delete),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "spending_alerts_card") {
                    SpendingAlertsCard(
                        enabled = uiState.spendingAlertsEnabled,
                        thresholds = uiState.spendingAlertThresholds,
                        thresholdsUnavailable = thresholdsUnavailable,
                        metricsAvailable = uiState.financialMetricsAvailable,
                        currentMonthOutcome = uiState.currentMonthOutcome,
                        persianDigits = uiState.usePersianDigits,
                        onToggleEnabled = onSpendingAlertsToggle,
                        onAddThreshold = onAddSpendingThreshold,
                        onRemoveThreshold = onRemoveSpendingThreshold,
                        onTestNotification = onTestSpendingAlert
                    )
                }

                item(key = "appearance_card") {
                    AppearanceSettingsCard(
                        themeMode = uiState.themeMode,
                        usePersianDigits = uiState.usePersianDigits,
                        onThemeModeChange = onThemeModeChange,
                        onPersianDigitsChange = onPersianDigitsChange
                    )
                }
            } else {
                // Custom SMS Patterns Tab
                item(key = "patterns_intro") {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoFixHigh,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = stringResource(R.string.settings_tab_patterns),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            Text(
                                text = stringResource(R.string.patterns_intro),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = onAddNewPattern,
                                    enabled = !patternsUnavailable,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("settings_add_pattern_button")
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.patterns_add_new), fontWeight = FontWeight.Bold)
                                }
                                OutlinedButton(
                                    onClick = onResetDefaultPatterns,
                                    enabled = !patternsUnavailable,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.testTag("settings_reset_patterns_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.RestartAlt,
                                        contentDescription = stringResource(R.string.patterns_reset_defaults),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (patternsUnavailable) {
                    item(key = "patterns_locked") {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_patterns_locked_card")
                        ) {
                            Text(
                                text = stringResource(R.string.storage_error_patterns_locked),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(18.dp)
                            )
                        }
                    }
                } else {
                    items(uiState.smsPatterns, key = { it.id }) { pattern ->
                        SmsPatternCard(
                            pattern = pattern,
                            persianDigits = uiState.usePersianDigits,
                            onToggle = { enabled -> onTogglePattern(pattern.id, enabled) },
                            onEdit = { onEditPattern(pattern.id) },
                            onDuplicate = { onDuplicatePattern(pattern) },
                            onDelete = { patternPendingDelete = pattern }
                        )
                    }
                }
            }

            item(key = "bottom_space") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = stringResource(
                            R.string.settings_app_version,
                            Formatters.formatDigits(BuildConfig.VERSION_NAME, uiState.usePersianDigits)
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    senderPendingDelete?.let { sender ->
        AlertDialog(
            onDismissRequest = { senderPendingDelete = null },
            title = { Text(stringResource(R.string.settings_delete_sender_title)) },
            text = { Text(stringResource(R.string.settings_delete_sender_confirm, sender)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteSender(sender)
                        senderPendingDelete = null
                    }
                ) {
                    Text(
                        text = stringResource(R.string.settings_confirm_yes),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { senderPendingDelete = null }) {
                    Text(stringResource(R.string.settings_confirm_no))
                }
            }
        )
    }

    patternPendingDelete?.let { pattern ->
        AlertDialog(
            onDismissRequest = { patternPendingDelete = null },
            title = { Text(stringResource(R.string.patterns_delete_confirm_title)) },
            text = { Text(stringResource(R.string.patterns_delete_confirm_msg, pattern.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeletePattern(pattern.id)
                        patternPendingDelete = null
                    }
                ) {
                    Text(
                        text = stringResource(R.string.settings_confirm_yes),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { patternPendingDelete = null }) {
                    Text(stringResource(R.string.settings_confirm_no))
                }
            }
        )
    }
    if (showResetLockedDialog) {
        AlertDialog(
            onDismissRequest = { showResetLockedDialog = false },
            title = { Text(stringResource(R.string.storage_reset_dialog_title)) },
            text = { Text(stringResource(R.string.storage_reset_dialog_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onResetLockedStorage()
                        showResetLockedDialog = false
                    },
                    modifier = Modifier.testTag("settings_confirm_reset_storage_button")
                ) {
                    Text(
                        text = stringResource(R.string.storage_reset_dialog_confirm),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetLockedDialog = false }) {
                    Text(stringResource(R.string.settings_confirm_no))
                }
            }
        )
    }
}

@Composable
private fun SettingsStorageErrorCard(
    status: SensitiveStorageStatus,
    onRetry: () -> Unit,
    onRetryPendingKeyCleanup: () -> Unit,
    onRequestReset: () -> Unit
) {
    val bodyRes = when {
        status.pendingKeyCleanup -> R.string.storage_error_partial_cleanup_body
        status.hasKeyUnavailableError -> R.string.storage_error_key_unavailable_body
        status.unavailableKeys.isNotEmpty() -> R.string.storage_error_unavailable_body
        else -> R.string.storage_error_migration_body
    }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_storage_error_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
                Text(
                    text = stringResource(R.string.storage_error_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = stringResource(bodyRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            if (status.canRetryPendingKeyCleanup) {
                Button(
                    onClick = onRetryPendingKeyCleanup,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_complete_cleanup_button")
                ) {
                    Text(stringResource(R.string.storage_action_complete_cleanup))
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("settings_storage_retry_button")
                    ) {
                        Text(stringResource(R.string.storage_action_retry))
                    }
                    if (status.canOfferControlledReset) {
                        Button(
                            onClick = onRequestReset,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("settings_storage_reset_button")
                        ) {
                            Text(stringResource(R.string.storage_action_reset_locked))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpendingAlertsCard(
    enabled: Boolean,
    thresholds: List<Long>,
    thresholdsUnavailable: Boolean,
    metricsAvailable: Boolean,
    currentMonthOutcome: Long,
    persianDigits: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onAddThreshold: (String) -> String?,
    onRemoveThreshold: (Long) -> Unit,
    onTestNotification: () -> Unit
) {
    val financial = LocalFinancialColors.current
    val numberTransformation = remember(persianDigits) {
        ThousandsSeparatorVisualTransformation(persianDigits)
    }
    var thresholdInput by remember { mutableStateOf("") }
    var thresholdError by remember { mutableStateOf<String?>(null) }
    val monthLabel = remember(persianDigits) {
        PersianDate.today().formatMonthYear(persianDigits)
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_spending_alerts_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.NotificationsActive,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.alerts_card_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.alerts_card_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Master switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.alerts_enable_label),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier.testTag("settings_alerts_enable_switch")
                )
            }

            // Current month spending summary
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.alerts_current_month_spend, monthLabel),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (metricsAvailable) {
                            Formatters.formatToman(currentMonthOutcome, persianDigits)
                        } else {
                            stringResource(R.string.dashboard_metrics_unavailable_value)
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = if (metricsAvailable) financial.outcome else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

            // Add new threshold input with comma visual transformation
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top
            ) {
                OutlinedTextField(
                    value = thresholdInput,
                    onValueChange = { raw ->
                        thresholdInput = Formatters.extractDigitsOnly(raw)
                        thresholdError = null
                    },
                    label = { Text(stringResource(R.string.alerts_threshold_input_hint)) },
                    isError = thresholdError != null,
                    supportingText = thresholdError?.let { err -> { Text(err) } },
                    singleLine = true,
                    visualTransformation = numberTransformation,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_alert_threshold_input")
                )
                Button(
                    onClick = {
                        val err = onAddThreshold(thresholdInput)
                        if (err == null) {
                            thresholdInput = ""
                        } else {
                            thresholdError = err
                        }
                    },
                    enabled = !thresholdsUnavailable,
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 16.dp),
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .testTag("settings_add_threshold_button")
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.alerts_add_threshold), fontWeight = FontWeight.Bold)
                }
            }

            // Quick preset threshold chips (comma-separated)
            val remainingPresets = if (thresholdsUnavailable) emptyList() else ThresholdPresets.filterNot { it in thresholds }
            if (remainingPresets.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    remainingPresets.forEach { preset ->
                        AssistChip(
                            onClick = { onAddThreshold(preset.toString()) },
                            label = {
                                Text("+ ${Formatters.formatNumber(preset, persianDigits)}")
                            },
                            modifier = Modifier.testTag("settings_preset_threshold_$preset")
                        )
                    }
                }
            }

            // List of configured thresholds
            if (thresholdsUnavailable) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.storage_error_thresholds_locked),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            } else if (thresholds.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.alerts_thresholds_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    thresholds.forEach { threshold ->
                        val exceeded = metricsAvailable && currentMonthOutcome > threshold
                        val progress = if (metricsAvailable && threshold > 0L) {
                            (currentMonthOutcome.toFloat() / threshold.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        val statusColor = when {
                            !metricsAvailable -> MaterialTheme.colorScheme.onSurfaceVariant
                            exceeded -> financial.outcome
                            else -> financial.income
                        }

                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (exceeded) {
                                financial.outcomeContainer.copy(alpha = 0.55f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_threshold_item_$threshold")
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            imageVector = when {
                                                !metricsAvailable -> Icons.Rounded.Lock
                                                exceeded -> Icons.Rounded.WarningAmber
                                                else -> Icons.Rounded.CheckCircle
                                            },
                                            contentDescription = null,
                                            tint = statusColor,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Column {
                                            Text(
                                                text = Formatters.formatToman(threshold, persianDigits),
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                            Text(
                                                text = when {
                                                    !metricsAvailable -> stringResource(R.string.dashboard_metrics_unavailable_value)
                                                    exceeded -> stringResource(R.string.alerts_threshold_exceeded)
                                                    else -> stringResource(
                                                        R.string.alerts_threshold_remaining,
                                                        Formatters.formatToman(
                                                            (threshold - currentMonthOutcome).coerceAtLeast(0L),
                                                            persianDigits
                                                        )
                                                    )
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = statusColor
                                            )
                                        }
                                    }

                                    IconButton(
                                        onClick = { onRemoveThreshold(threshold) },
                                        modifier = Modifier.testTag("delete_threshold_$threshold")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteOutline,
                                            contentDescription = stringResource(R.string.patterns_delete),
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }

                                LinearProgressIndicator(
                                    progress = { progress },
                                    color = statusColor,
                                    trackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(CircleShape)
                                )
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onTestNotification,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_test_notification_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.NotificationsActive,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.alerts_test_button))
            }
        }
    }
}

@Composable
private fun SmsPatternCard(
    pattern: SmsPattern,
    persianDigits: Boolean,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("pattern_card_${pattern.id}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = pattern.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (pattern.isBuiltIn) {
                                MaterialTheme.colorScheme.surfaceVariant
                            } else {
                                MaterialTheme.colorScheme.primaryContainer
                            }
                        ) {
                            Text(
                                text = if (pattern.isBuiltIn) {
                                    stringResource(R.string.patterns_builtin_badge)
                                } else {
                                    stringResource(R.string.patterns_custom_badge)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (pattern.isBuiltIn) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    val unitText = if (pattern.currencyUnit == CurrencyUnit.RIAL) "ریال ← تومان" else "تومان"
                    val amountModeText = when (pattern.amountMode) {
                        ExtractionMode.AUTO_KEYWORD -> "مبلغ هوشمند"
                        ExtractionMode.LINE_INDEX -> "مبلغ از خط ${Formatters.formatNumber(pattern.amountLineIndex.toLong(), persianDigits)}"
                        ExtractionMode.REGEX -> "مبلغ با Regex"
                    }
                    Text(
                        text = "$unitText  •  $amountModeText",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Switch(
                    checked = pattern.isEnabled,
                    onCheckedChange = onToggle,
                    modifier = Modifier.testTag("pattern_switch_${pattern.id}")
                )
            }

            if (pattern.senderKeywords.isNotEmpty()) {
                Text(
                    text = "فرستنده‌ها: ${pattern.senderKeywords.joinToString("، ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onEdit,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("pattern_edit_${pattern.id}")
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.patterns_edit))
                }

                OutlinedButton(
                    onClick = onDuplicate,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("pattern_duplicate_${pattern.id}")
                ) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.patterns_duplicate))
                }

                if (!pattern.isBuiltIn) {
                    Spacer(Modifier.weight(1f))
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.testTag("pattern_delete_${pattern.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = stringResource(R.string.patterns_delete),
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppearanceSettingsCard(
    themeMode: ThemeMode,
    usePersianDigits: Boolean,
    onThemeModeChange: (ThemeMode) -> Unit,
    onPersianDigitsChange: (Boolean) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_appearance),
                style = MaterialTheme.typography.titleSmall
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = themeMode == ThemeMode.SYSTEM,
                    onClick = { onThemeModeChange(ThemeMode.SYSTEM) },
                    label = { Text(stringResource(R.string.settings_theme_system)) },
                    modifier = Modifier.weight(1f)
                )
                FilterChip(
                    selected = themeMode == ThemeMode.LIGHT,
                    onClick = { onThemeModeChange(ThemeMode.LIGHT) },
                    label = { Text(stringResource(R.string.settings_theme_light)) },
                    modifier = Modifier.weight(1f)
                )
                FilterChip(
                    selected = themeMode == ThemeMode.DARK,
                    onClick = { onThemeModeChange(ThemeMode.DARK) },
                    label = { Text(stringResource(R.string.settings_theme_dark)) },
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.settings_persian_digits),
                    style = MaterialTheme.typography.bodyMedium
                )
                Switch(
                    checked = usePersianDigits,
                    onCheckedChange = onPersianDigitsChange,
                    modifier = Modifier.testTag("settings_persian_digits_switch")
                )
            }
        }
    }
}
