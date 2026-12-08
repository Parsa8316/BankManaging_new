package com.bankmanaging.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalance
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.Canvas
import androidx.compose.material.icons.rounded.Lock
import com.bankmanaging.app.R
import com.bankmanaging.app.data.SmsParser
import com.bankmanaging.app.model.BankTransaction
import com.bankmanaging.app.model.DefaultSmsPatterns
import com.bankmanaging.app.model.PersianDate
import com.bankmanaging.app.model.TransactionFilter
import com.bankmanaging.app.model.TransactionKind
import com.bankmanaging.app.ui.components.ExpensePieChartCard
import com.bankmanaging.app.ui.components.TransactionDetailSheet
import com.bankmanaging.app.ui.scene3d.Camera3D
import com.bankmanaging.app.ui.scene3d.Material3D
import com.bankmanaging.app.ui.scene3d.MeshBuilder
import com.bankmanaging.app.ui.scene3d.Scene3DRenderer.renderMesh
import com.bankmanaging.app.ui.scene3d.StudioLighting
import com.bankmanaging.app.ui.scene3d.Vec3
import com.bankmanaging.app.ui.theme.LocalFinancialColors
import com.bankmanaging.app.ui.util.Formatters
import com.bankmanaging.app.viewmodel.BankUiState
import com.bankmanaging.app.viewmodel.FinancialDataIntegrity
import com.bankmanaging.app.viewmodel.SensitiveStorageStatus

@Composable
fun DashboardScreen(
    uiState: BankUiState,
    onRequestSmsPermission: () -> Unit,
    onRefresh: () -> Unit,
    onSearchChange: (String) -> Unit,
    onClearFilters: () -> Unit,
    onSelectCurrentMonth: () -> Unit,
    onSelectPreviousMonth: () -> Unit,
    onSelectAllMonths: () -> Unit,
    onToggleIgnoreTransaction: (Long) -> Unit,
    onOpen3DStudio: () -> Unit,
    onOpenFilter: () -> Unit,
    onOpenSettings: () -> Unit,
    onRetryStorageRecovery: () -> Unit = {},
    onRetryPendingKeyCleanup: () -> Unit = {},
    onAnalyzeSingleSms: (String, String) -> BankTransaction,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedTransaction by remember { mutableStateOf<BankTransaction?>(null) }
    var showQuickAnalyzer by remember { mutableStateOf(false) }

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
            item(key = "header") {
                DashboardTopHeader(
                    transactionCount = uiState.filteredTransactions.size,
                    ignoredCount = uiState.ignoredCountInFiltered,
                    persianDigits = uiState.usePersianDigits,
                    onOpen3DStudio = onOpen3DStudio,
                    onAnalyzeClick = { showQuickAnalyzer = true },
                    onRefreshClick = onRefresh
                )
            }

            if (uiState.storageStatus.hasAnyIssue) {
                item(key = "storage_error_banner") {
                    DashboardStorageErrorBanner(
                        status = uiState.storageStatus,
                        onRetry = onRetryStorageRecovery,
                        onRetryPendingKeyCleanup = onRetryPendingKeyCleanup,
                        onOpenSettings = onOpenSettings
                    )
                }
            }

            if (!uiState.hasSmsPermission) {
                item(key = "permission_banner") {
                    PermissionRequestCard(onGrantClick = onRequestSmsPermission)
                }
            }

            item(key = "hero_summary") {
                FinancialHeroCard(
                    totalIncome = uiState.totalIncome,
                    totalOutcome = uiState.totalOutcome,
                    netFlow = uiState.netFlow,
                    latestBalance = uiState.latestBalance,
                    metricsAvailable = uiState.financialMetricsAvailable,
                    persianDigits = uiState.usePersianDigits,
                    onOpen3DStudio = onOpen3DStudio
                )
            }

            item(key = "period_selector") {
                PeriodQuickSwitchRow(
                    filter = uiState.filter,
                    persianDigits = uiState.usePersianDigits,
                    onSelectCurrentMonth = onSelectCurrentMonth,
                    onSelectPreviousMonth = onSelectPreviousMonth,
                    onSelectAllMonths = onSelectAllMonths
                )
            }

            item(key = "expense_pie_chart") {
                if (uiState.financialMetricsAvailable) {
                    ExpensePieChartCard(
                        slices = uiState.expenseBreakdown,
                        totalOutcome = uiState.totalOutcome,
                        persianDigits = uiState.usePersianDigits
                    )
                } else {
                    MetricsUnavailableChartCard()
                }
            }

            item(key = "search_bar") {
                SearchAndFilterBar(
                    searchQuery = uiState.filter.searchQuery,
                    activeFilterCount = uiState.filter.activeCount,
                    persianDigits = uiState.usePersianDigits,
                    onSearchChange = onSearchChange,
                    onOpenFilter = onOpenFilter,
                    onClearFilters = onClearFilters
                )
            }

            if (uiState.isLoading) {
                item(key = "loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }
            } else if (uiState.filteredTransactions.isEmpty()) {
                item(key = "empty") {
                    val hasEffectiveSenders = remember(uiState.bankSenders, uiState.smsPatterns) {
                        SmsParser.buildEffectiveSenders(
                            userSenders = uiState.bankSenders,
                            patterns = uiState.smsPatterns
                        ).isNotEmpty()
                    }
                    val emptyPresentation = FinancialDataIntegrity.classifyDashboardEmptyState(
                        hasSmsPermission = uiState.hasSmsPermission,
                        smsProcessingBlocked = uiState.smsProcessingBlocked,
                        hasConfiguredSenders = hasEffectiveSenders,
                        filter = uiState.filter
                    )
                    EmptyTransactionsCard(
                        presentation = emptyPresentation,
                        hasActiveFilter = uiState.filter.isActive,
                        onRequestSmsPermission = onRequestSmsPermission,
                        onOpenSettings = onOpenSettings,
                        onClearFilters = onClearFilters,
                        onSelectAllMonths = onSelectAllMonths,
                        onOpenAnalyzer = { showQuickAnalyzer = true }
                    )
                }
            } else {
                items(
                    items = uiState.filteredTransactions,
                    key = { "${it.id}_${it.timestampMillis}" }
                ) { tx ->
                    val isIgnored = tx.id in uiState.ignoredTransactionIds
                    TransactionItemCard(
                        transaction = tx,
                        isIgnored = isIgnored,
                        persianDigits = uiState.usePersianDigits,
                        onClick = { selectedTransaction = tx }
                    )
                }
            }

            item(key = "bottom_spacer") {
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    selectedTransaction?.let { tx ->
        val copiedMsg = stringResource(R.string.detail_copied_toast)
        val isIgnored = tx.id in uiState.ignoredTransactionIds
        TransactionDetailSheet(
            transaction = tx,
            isIgnored = isIgnored,
            persianDigits = uiState.usePersianDigits,
            onToggleIgnore = { onToggleIgnoreTransaction(tx.id) },
            onDismiss = { selectedTransaction = null },
            onCopied = { onShowMessage(copiedMsg) }
        )
    }

    if (showQuickAnalyzer) {
        QuickSmsAnalyzerSheet(
            persianDigits = uiState.usePersianDigits,
            onAnalyze = onAnalyzeSingleSms,
            onDismiss = { showQuickAnalyzer = false }
        )
    }
}

@Composable
private fun DashboardTopHeader(
    transactionCount: Int,
    ignoredCount: Int,
    persianDigits: Boolean,
    onOpen3DStudio: () -> Unit,
    onAnalyzeClick: () -> Unit,
    onRefreshClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground
            )
            val countText = stringResource(
                R.string.dashboard_transaction_count,
                Formatters.formatNumber(transactionCount.toLong(), persianDigits)
            )
            val subtitle = if (ignoredCount > 0) {
                val ignoredLabel = stringResource(
                    R.string.dashboard_ignored_count,
                    Formatters.formatNumber(ignoredCount.toLong(), persianDigits)
                )
                "$countText  •  $ignoredLabel"
            } else {
                countText
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            IconButton(
                onClick = onOpen3DStudio,
                modifier = Modifier.testTag("dashboard_3d_studio_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.ViewInAr,
                    contentDescription = stringResource(R.string.scene3d_open_button),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            IconButton(
                onClick = onAnalyzeClick,
                modifier = Modifier.testTag("dashboard_quick_analyzer_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Science,
                    contentDescription = stringResource(R.string.dashboard_test_parser),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            IconButton(
                onClick = onRefreshClick,
                modifier = Modifier.testTag("dashboard_refresh_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.dashboard_refresh),
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
        }
    }
}

@Composable
private fun PeriodQuickSwitchRow(
    filter: TransactionFilter,
    persianDigits: Boolean,
    onSelectCurrentMonth: () -> Unit,
    onSelectPreviousMonth: () -> Unit,
    onSelectAllMonths: () -> Unit
) {
    val currentMonthName = remember(persianDigits) {
        PersianDate.today().monthName()
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilterChip(
            selected = filter.isCurrentMonthRange,
            onClick = onSelectCurrentMonth,
            label = {
                Text(
                    text = "${stringResource(R.string.period_current_month)} ($currentMonthName)",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.CalendarMonth,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
            },
            modifier = Modifier.testTag("dashboard_period_current_month")
        )
        FilterChip(
            selected = filter.isPreviousMonthRange,
            onClick = onSelectPreviousMonth,
            label = {
                Text(
                    text = stringResource(R.string.period_previous_month),
                    maxLines = 1
                )
            },
            modifier = Modifier.testTag("dashboard_period_previous_month")
        )
        FilterChip(
            selected = filter.hasNoDateRange,
            onClick = onSelectAllMonths,
            label = {
                Text(
                    text = stringResource(R.string.period_all_months),
                    maxLines = 1
                )
            },
            modifier = Modifier.testTag("dashboard_period_all_months")
        )
    }
}

@Composable
private fun FinancialHeroCard(
    totalIncome: Long,
    totalOutcome: Long,
    netFlow: Long,
    latestBalance: Long?,
    metricsAvailable: Boolean,
    persianDigits: Boolean,
    onOpen3DStudio: () -> Unit
) {
    val financial = LocalFinancialColors.current
    val totalFlow = (totalIncome + totalOutcome).coerceAtLeast(1L)
    val incomeRatio by animateFloatAsState(
        targetValue = if (!metricsAvailable || totalIncome + totalOutcome == 0L) 0.5f else totalIncome.toFloat() / totalFlow.toFloat(),
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = "incomeRatio"
    )

    var heroTimeSec by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var lastNanos = 0L
        while (true) {
            withFrameNanos { nanos ->
                if (lastNanos == 0L) {
                    lastNanos = nanos
                } else {
                    val dt = ((nanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    lastNanos = nanos
                    heroTimeSec += dt
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(financial.heroStart, financial.heroEnd)
                )
            )
            .drawBehind {
                drawCircle(
                    color = Color.White.copy(alpha = 0.08f),
                    radius = size.width * 0.42f,
                    center = Offset(size.width * 0.12f, size.height * 0.05f)
                )
                drawCircle(
                    color = Color(0xFF38BDF8).copy(alpha = 0.14f),
                    radius = size.width * 0.34f,
                    center = Offset(size.width * 0.92f, size.height * 0.95f)
                )
            }
    ) {
        // Live 3D floating golden gyroscope & crystal ornament in the hero background
        Canvas(
            modifier = Modifier
                .matchParentSize()
        ) {
            val builder = MeshBuilder()
            val pos = Vec3(-1.35f, 0.25f, 0f)
            builder.addTorusRing(
                center = pos,
                majorRadius = 0.95f,
                minorRadius = 0.06f,
                majorSegments = 20,
                minorSegments = 6,
                material = Material3D(
                    baseColor = Color(0xFF93C5FD),
                    metalness = 0.85f,
                    roughness = 0.2f,
                    alpha = 0.32f
                ),
                rotX = heroTimeSec * 0.55f,
                rotY = heroTimeSec * 0.35f
            )
            builder.addCrystalGem(
                center = pos,
                radiusX = 0.36f,
                radiusY = 0.48f,
                radiusZ = 0.36f,
                material = Material3D(
                    baseColor = if (netFlow >= 0L) Color(0xFF34D399) else Color(0xFFFB7185),
                    metalness = 0.85f,
                    roughness = 0.16f,
                    emissive = Color(0xFF38BDF8),
                    emissiveStrength = 0.25f,
                    alpha = 0.38f
                ),
                rotY = -heroTimeSec * 0.85f
            )
            renderMesh(
                faces = builder.faces,
                camera = Camera3D(yaw = 0.25f, pitch = 0.22f, distance = 5.4f, fovScale = 1.4f, targetY = 0f),
                lighting = StudioLighting(fogColor = financial.heroEnd)
            )
        }

        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.dashboard_net_balance),
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White.copy(alpha = 0.78f)
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (metricsAvailable) {
                            Formatters.formatToman(netFlow, persianDigits, showSign = true)
                        } else {
                            stringResource(R.string.dashboard_metrics_unavailable_value)
                        },
                        style = MaterialTheme.typography.headlineMedium,
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                    if (!metricsAvailable) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.dashboard_metrics_unavailable_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.78f)
                        )
                    }
                }

                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        onClick = onOpen3DStudio,
                        color = Color.White.copy(alpha = 0.18f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("hero_open_3d_studio_chip")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ViewInAr,
                                contentDescription = null,
                                tint = Color(0xFFFDE68A),
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = stringResource(R.string.scene3d_open_button),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    if (metricsAvailable && latestBalance != null) {
                        Surface(
                            color = Color.White.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                horizontalAlignment = Alignment.End
                            ) {
                                Text(
                                    text = stringResource(R.string.dashboard_latest_balance),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White.copy(alpha = 0.8f)
                                )
                                Text(
                                    text = Formatters.formatToman(latestBalance, persianDigits),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }

            // Ratio progress bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.18f))
            ) {
                if (metricsAvailable) {
                    Box(
                        modifier = Modifier
                            .weight(incomeRatio.coerceIn(0.05f, 0.95f))
                            .fillMaxSize()
                            .background(Color(0xFF34D399))
                    )
                    Box(
                        modifier = Modifier
                            .weight((1f - incomeRatio).coerceIn(0.05f, 0.95f))
                            .fillMaxSize()
                            .background(Color(0xFFFB7185))
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                HeroStatChip(
                    label = stringResource(R.string.dashboard_total_income),
                    amount = if (metricsAvailable) {
                        Formatters.formatToman(totalIncome, persianDigits)
                    } else {
                        stringResource(R.string.dashboard_metrics_unavailable_value)
                    },
                    dotColor = Color(0xFF34D399),
                    modifier = Modifier.weight(1f)
                )
                HeroStatChip(
                    label = stringResource(R.string.dashboard_total_outcome),
                    amount = if (metricsAvailable) {
                        Formatters.formatToman(totalOutcome, persianDigits)
                    } else {
                        stringResource(R.string.dashboard_metrics_unavailable_value)
                    },
                    dotColor = Color(0xFFFB7185),
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun HeroStatChip(
    label: String,
    amount: String,
    dotColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = Color.White.copy(alpha = 0.12f)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.85f)
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = amount,
                style = MaterialTheme.typography.titleSmall,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PermissionRequestCard(onGrantClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth()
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
                    imageVector = Icons.Rounded.Sms,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.permission_sms_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
            Text(
                text = stringResource(R.string.permission_sms_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
            )
            Button(
                onClick = onGrantClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("grant_sms_permission_button")
            ) {
                Text(stringResource(R.string.permission_sms_grant))
            }
        }
    }
}

@Composable
private fun SearchAndFilterBar(
    searchQuery: String,
    activeFilterCount: Int,
    persianDigits: Boolean,
    onSearchChange: (String) -> Unit,
    onOpenFilter: () -> Unit,
    onClearFilters: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchChange,
                placeholder = {
                    Text(
                        text = stringResource(R.string.dashboard_search_hint),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null
                    )
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { onSearchChange("") }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "پاک کردن جستجو"
                            )
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag("dashboard_search_input")
            )

            FilledTonalButton(
                onClick = onOpenFilter,
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 16.dp),
                modifier = Modifier.testTag("dashboard_filter_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.FilterList,
                    contentDescription = stringResource(R.string.nav_filter),
                    modifier = Modifier.size(20.dp)
                )
                if (activeFilterCount > 0) {
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = Formatters.formatDigits(activeFilterCount.toString(), persianDigits),
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        AnimatedVisibility(visible = activeFilterCount > 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${Formatters.formatDigits(activeFilterCount.toString(), persianDigits)} ${stringResource(R.string.dashboard_active_filters)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                TextButton(
                    onClick = onClearFilters,
                    modifier = Modifier.testTag("dashboard_clear_filters_button")
                ) {
                    Text(stringResource(R.string.dashboard_clear_filters))
                }
            }
        }
    }
}

@Composable
private fun TransactionItemCard(
    transaction: BankTransaction,
    isIgnored: Boolean,
    persianDigits: Boolean,
    onClick: () -> Unit
) {
    val financial = LocalFinancialColors.current
    val (accentColor, containerColor, icon) = when (transaction.kind) {
        TransactionKind.INCOME -> Triple(
            if (isIgnored) financial.incomeMuted else financial.income,
            if (isIgnored) financial.incomeMutedContainer else financial.incomeContainer,
            Icons.Rounded.ArrowDownward
        )
        TransactionKind.OUTCOME -> Triple(
            if (isIgnored) financial.outcomeMuted else financial.outcome,
            if (isIgnored) financial.outcomeMutedContainer else financial.outcomeContainer,
            Icons.Rounded.ArrowUpward
        )
        TransactionKind.OTHER -> Triple(
            if (isIgnored) financial.otherMuted else financial.other,
            if (isIgnored) financial.otherMutedContainer else financial.otherContainer,
            Icons.Rounded.Info
        )
    }

    val cardColor = if (isIgnored) {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
    } else {
        MaterialTheme.colorScheme.surface
    }
    val titleColor = if (isIgnored) {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.50f)
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val secondaryColor = if (isIgnored) {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.52f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = cardColor,
        tonalElevation = if (isIgnored) 0.dp else 1.dp,
        border = if (isIgnored) BorderStroke(1.dp, accentColor.copy(alpha = 0.28f)) else null,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .testTag("transaction_card_${transaction.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(containerColor),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isIgnored) Icons.Rounded.VisibilityOff else icon,
                    contentDescription = transaction.type,
                    tint = accentColor,
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = transaction.type,
                        style = MaterialTheme.typography.titleSmall,
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isIgnored) {
                        Surface(
                            color = containerColor,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.tx_ignored_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = accentColor,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                maxLines = 1
                            )
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(
                            alpha = if (isIgnored) 0.55f else 1f
                        ),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = transaction.bankName,
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryColor,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = transaction.formattedDateTime(persianDigits),
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryColor,
                        maxLines = 1
                    )
                }
            }

            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = Formatters.formatToman(
                        amount = if (transaction.kind == TransactionKind.OUTCOME) -transaction.amountToman else transaction.amountToman,
                        persianDigits = persianDigits,
                        showSign = transaction.kind != TransactionKind.OTHER
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    color = accentColor,
                    fontWeight = FontWeight.Bold,
                    textDecoration = if (isIgnored) TextDecoration.LineThrough else TextDecoration.None
                )
                if (transaction.balanceToman != null) {
                    Text(
                        text = "مانده: ${Formatters.formatNumber(transaction.balanceToman, persianDigits)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryColor
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricsUnavailableChartCard() {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dashboard_metrics_unavailable_chart")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.errorContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(22.dp)
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = stringResource(R.string.chart_expense_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.dashboard_metrics_unavailable_chart),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DashboardStorageErrorBanner(
    status: SensitiveStorageStatus,
    onRetry: () -> Unit,
    onRetryPendingKeyCleanup: () -> Unit,
    onOpenSettings: () -> Unit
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
            .testTag("dashboard_storage_error_banner")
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
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = stringResource(bodyRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = if (status.canRetryPendingKeyCleanup) onRetryPendingKeyCleanup else onRetry,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("dashboard_storage_retry_button")
                ) {
                    Text(
                        stringResource(
                            if (status.canRetryPendingKeyCleanup) R.string.storage_action_complete_cleanup
                            else R.string.storage_action_retry
                        )
                    )
                }
                Button(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("dashboard_storage_settings_button")
                ) {
                    Text(stringResource(R.string.nav_settings))
                }
            }
        }
    }
}

@Composable
private fun EmptyTransactionsCard(
    presentation: FinancialDataIntegrity.DashboardEmptyPresentation,
    hasActiveFilter: Boolean,
    onRequestSmsPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    onClearFilters: () -> Unit,
    onSelectAllMonths: () -> Unit,
    onOpenAnalyzer: () -> Unit
) {
    val isStorageUnavailable =
        presentation == FinancialDataIntegrity.DashboardEmptyPresentation.STORAGE_UNAVAILABLE
    val isPermissionMissing =
        presentation == FinancialDataIntegrity.DashboardEmptyPresentation.SMS_PERMISSION_MISSING

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dashboard_empty_card_${presentation.name.lowercase()}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(
                        if (isStorageUnavailable) MaterialTheme.colorScheme.errorContainer
                        else MaterialTheme.colorScheme.primaryContainer
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = when {
                        isStorageUnavailable -> Icons.Rounded.Lock
                        isPermissionMissing -> Icons.Rounded.Sms
                        else -> Icons.Rounded.AccountBalance
                    },
                    contentDescription = null,
                    tint = if (isStorageUnavailable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(32.dp)
                )
            }

            Text(
                text = when (presentation) {
                    FinancialDataIntegrity.DashboardEmptyPresentation.STORAGE_UNAVAILABLE ->
                        stringResource(R.string.storage_error_dashboard_empty_title)
                    FinancialDataIntegrity.DashboardEmptyPresentation.SMS_PERMISSION_MISSING ->
                        stringResource(R.string.dashboard_empty_no_permission_title)
                    else ->
                        stringResource(R.string.dashboard_empty_title)
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            Text(
                text = when (presentation) {
                    FinancialDataIntegrity.DashboardEmptyPresentation.STORAGE_UNAVAILABLE ->
                        stringResource(R.string.storage_error_dashboard_empty_body)
                    FinancialDataIntegrity.DashboardEmptyPresentation.SMS_PERMISSION_MISSING ->
                        stringResource(R.string.dashboard_empty_no_permission_body)
                    FinancialDataIntegrity.DashboardEmptyPresentation.NO_SENDERS_CONFIGURED ->
                        stringResource(R.string.dashboard_empty_no_senders)
                    FinancialDataIntegrity.DashboardEmptyPresentation.NO_TRANSACTIONS_THIS_MONTH ->
                        "در ماه جاری تراکنشی یافت نشد. می‌توانید همه ماه‌ها را مشاهده کنید."
                    FinancialDataIntegrity.DashboardEmptyPresentation.NO_MATCHING_TRANSACTIONS ->
                        stringResource(R.string.dashboard_empty_no_matches)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.height(4.dp))

            when (presentation) {
                FinancialDataIntegrity.DashboardEmptyPresentation.SMS_PERMISSION_MISSING -> {
                    Button(
                        onClick = onRequestSmsPermission,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("empty_grant_sms_permission_button")
                    ) {
                        Text(stringResource(R.string.permission_sms_grant))
                    }
                }
                FinancialDataIntegrity.DashboardEmptyPresentation.NO_TRANSACTIONS_THIS_MONTH -> {
                    FilledTonalButton(
                        onClick = onSelectAllMonths,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("empty_show_all_months_button")
                    ) {
                        Text(stringResource(R.string.period_all_months))
                    }
                }
                FinancialDataIntegrity.DashboardEmptyPresentation.NO_MATCHING_TRANSACTIONS -> {
                    if (hasActiveFilter) {
                        Button(
                            onClick = onClearFilters,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.dashboard_clear_filters))
                        }
                    }
                }
                else -> Unit
            }

            Button(
                onClick = onOpenSettings,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("empty_go_settings_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.dashboard_go_to_settings))
            }

            if (!isStorageUnavailable) {
                OutlinedButton(
                    onClick = onOpenAnalyzer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("empty_quick_analyzer_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Science,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.dashboard_test_parser))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickSmsAnalyzerSheet(
    persianDigits: Boolean,
    onAnalyze: (String, String) -> BankTransaction,
    onDismiss: () -> Unit
) {
    var smsText by remember { mutableStateOf(DefaultSmsPatterns.bluBank.sampleSms) }
    var senderText by remember { mutableStateOf("BluBank") }
    val parsed = remember(smsText, senderText) {
        if (smsText.isBlank()) null else onAnalyze(smsText, senderText)
    }
    val financial = LocalFinancialColors.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.dashboard_test_parser),
                style = MaterialTheme.typography.titleLarge
            )
            Text(
                text = "متن هر پیامک بانکی را وارد کنید تا نحوه تشخیص آن توسط الگوهای فعال را بررسی کنید.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            OutlinedTextField(
                value = senderText,
                onValueChange = { senderText = it },
                label = { Text("نام یا شماره فرستنده (اختیاری)") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = smsText,
                onValueChange = { smsText = it },
                label = { Text("متن پیامک بانکی") },
                minLines = 4,
                maxLines = 7,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("quick_analyzer_sms_input")
            )

            parsed?.let { tx ->
                val kindColor = when (tx.kind) {
                    TransactionKind.INCOME -> financial.income
                    TransactionKind.OUTCOME -> financial.outcome
                    TransactionKind.OTHER -> financial.other
                }
                val kindLabel = when (tx.kind) {
                    TransactionKind.INCOME -> "واریز (دریافتی)"
                    TransactionKind.OUTCOME -> "برداشت (خرجی)"
                    TransactionKind.OTHER -> "سایر / اطلاع‌رسانی"
                }
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("وضعیت تشخیص:", style = MaterialTheme.typography.bodySmall)
                            Text(kindLabel, color = kindColor, fontWeight = FontWeight.Bold)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("بانک / الگو:", style = MaterialTheme.typography.bodySmall)
                            Text("${tx.bankName} (${tx.matchedPatternName})", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("نوع عملیات:", style = MaterialTheme.typography.bodySmall)
                            Text(tx.type, fontWeight = FontWeight.SemiBold)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("مبلغ:", style = MaterialTheme.typography.bodySmall)
                            Text(Formatters.formatToman(tx.amountToman, persianDigits), color = kindColor, fontWeight = FontWeight.Bold)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("موجودی:", style = MaterialTheme.typography.bodySmall)
                            Text(
                                tx.balanceToman?.let { Formatters.formatToman(it, persianDigits) } ?: "تشخیص داده نشد",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("تاریخ و ساعت:", style = MaterialTheme.typography.bodySmall)
                            Text(tx.formattedDateTime(persianDigits))
                        }
                    }
                }
            }

            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.detail_close))
            }
        }
    }
}
