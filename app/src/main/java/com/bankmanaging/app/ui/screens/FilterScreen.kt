package com.bankmanaging.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.UnfoldLess
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bankmanaging.app.R
import com.bankmanaging.app.model.PersianDate
import com.bankmanaging.app.model.TransactionFilter
import com.bankmanaging.app.ui.components.ShamsiDatePickerDialog
import com.bankmanaging.app.ui.util.Formatters
import com.bankmanaging.app.ui.util.ThousandsSeparatorVisualTransformation
import com.bankmanaging.app.viewmodel.BankUiState

private val ClassicBluTypes = listOf(
    "آن باکس", "واریز پول", "سود شما",
    "برداشت پول", "این باکس", "پرداخت قبض",
    "شارژ شدی", "آنلاین شدی"
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FilterScreen(
    uiState: BankUiState,
    onFilterChange: (TransactionFilter) -> Unit,
    onResetFilter: () -> Unit,
    onViewResults: () -> Unit,
    modifier: Modifier = Modifier
) {
    val filter = uiState.filter
    val persianDigits = uiState.usePersianDigits
    val numberTransformation = remember(persianDigits) {
        ThousandsSeparatorVisualTransformation(persianDigits)
    }

    // Raw Latin-digit text fields synced cleanly with filter state
    var minAmountText by remember { mutableStateOf(filter.minAmount?.toString().orEmpty()) }
    var maxAmountText by remember { mutableStateOf(filter.maxAmount?.toString().orEmpty()) }
    var minBalanceText by remember { mutableStateOf(filter.minBalance?.toString().orEmpty()) }
    var maxBalanceText by remember { mutableStateOf(filter.maxBalance?.toString().orEmpty()) }

    LaunchedEffect(filter.minAmount) {
        if (Formatters.parseOptionalLong(minAmountText) != filter.minAmount) {
            minAmountText = filter.minAmount?.toString().orEmpty()
        }
    }
    LaunchedEffect(filter.maxAmount) {
        if (Formatters.parseOptionalLong(maxAmountText) != filter.maxAmount) {
            maxAmountText = filter.maxAmount?.toString().orEmpty()
        }
    }
    LaunchedEffect(filter.minBalance) {
        if (Formatters.parseOptionalLong(minBalanceText) != filter.minBalance) {
            minBalanceText = filter.minBalance?.toString().orEmpty()
        }
    }
    LaunchedEffect(filter.maxBalance) {
        if (Formatters.parseOptionalLong(maxBalanceText) != filter.maxBalance) {
            maxBalanceText = filter.maxBalance?.toString().orEmpty()
        }
    }

    // Collapsible section states
    var kindExpanded by rememberSaveable { mutableStateOf(true) }
    var dateExpanded by rememberSaveable { mutableStateOf(true) }
    var amountExpanded by rememberSaveable { mutableStateOf(false) }
    var balanceExpanded by rememberSaveable { mutableStateOf(false) }
    var typesExpanded by rememberSaveable { mutableStateOf(false) }
    var banksExpanded by rememberSaveable { mutableStateOf(false) }
    var descriptionExpanded by rememberSaveable { mutableStateOf(false) }

    val allExpanded = kindExpanded && dateExpanded && amountExpanded &&
        balanceExpanded && typesExpanded &&
        (uiState.availableBanks.isEmpty() || banksExpanded) && descriptionExpanded

    var showFromDatePicker by remember { mutableStateOf(false) }
    var showToDatePicker by remember { mutableStateOf(false) }

    val allTypeChoices = remember(uiState.availableTypes) {
        (uiState.availableTypes + ClassicBluTypes).distinct()
    }

    val amountRangeInvalid = filter.minAmount != null && filter.maxAmount != null && filter.minAmount > filter.maxAmount
    val balanceRangeInvalid = filter.minBalance != null && filter.maxBalance != null && filter.minBalance > filter.maxBalance
    val dateRangeInvalid = filter.fromDate != null && filter.toDate != null && filter.fromDate > filter.toDate

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header + Expand/Collapse All button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.filter_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(R.string.filter_live_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                TextButton(
                    onClick = {
                        val target = !allExpanded
                        kindExpanded = target
                        dateExpanded = target
                        amountExpanded = target
                        balanceExpanded = target
                        typesExpanded = target
                        banksExpanded = target
                        descriptionExpanded = target
                    },
                    modifier = Modifier.testTag("filter_toggle_all_sections_button")
                ) {
                    Icon(
                        imageVector = if (allExpanded) Icons.Rounded.UnfoldLess else Icons.Rounded.UnfoldMore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(
                            if (allExpanded) R.string.filter_collapse_all else R.string.filter_expand_all
                        ),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }

            // Live results preview banner (confirms automatic filtering immediately)
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(
                                R.string.dashboard_transaction_count,
                                Formatters.formatNumber(uiState.filteredTransactions.size.toLong(), persianDigits)
                            ),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "واریز: ${Formatters.formatToman(uiState.totalIncome, persianDigits)}  •  برداشت: ${Formatters.formatToman(uiState.totalOutcome, persianDigits)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = onViewResults,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("filter_view_results_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ReceiptLong,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(
                                R.string.filter_view_results,
                                Formatters.formatNumber(uiState.filteredTransactions.size.toLong(), persianDigits)
                            ),
                            maxLines = 1
                        )
                    }
                }
            }

            // 1. Transaction Kind
            val kindSubtitle = buildList {
                if (filter.includeIncome) add("دریافتی")
                if (filter.includeOutcome) add("خرجی")
                if (filter.includeOther) add("سایر")
            }.let { list ->
                when {
                    list.size == 3 -> stringResource(R.string.filter_section_all)
                    list.isEmpty() -> "هیچ‌کدام"
                    else -> list.joinToString("، ")
                }
            }
            CollapsibleFilterSectionCard(
                title = stringResource(R.string.filter_kind_section),
                subtitle = kindSubtitle,
                isActive = !filter.includeIncome || !filter.includeOutcome || !filter.includeOther,
                expanded = kindExpanded,
                onToggleExpand = { kindExpanded = !kindExpanded },
                headerTag = "filter_section_kind"
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    KindChip(
                        label = stringResource(R.string.filter_kind_income),
                        selected = filter.includeIncome,
                        onClick = { onFilterChange(filter.copy(includeIncome = !filter.includeIncome)) },
                        tag = "filter_kind_income"
                    )
                    KindChip(
                        label = stringResource(R.string.filter_kind_outcome),
                        selected = filter.includeOutcome,
                        onClick = { onFilterChange(filter.copy(includeOutcome = !filter.includeOutcome)) },
                        tag = "filter_kind_outcome"
                    )
                    KindChip(
                        label = stringResource(R.string.filter_kind_other),
                        selected = filter.includeOther,
                        onClick = { onFilterChange(filter.copy(includeOther = !filter.includeOther)) },
                        tag = "filter_kind_other"
                    )
                }
            }

            // 2. Shamsi Date Range
            val dateSubtitle = when {
                filter.isCurrentMonthRange -> "${stringResource(R.string.period_current_month)} (${PersianDate.today().monthName()})"
                filter.isPreviousMonthRange -> stringResource(R.string.period_previous_month)
                filter.fromDate != null && filter.toDate != null ->
                    "${filter.fromDate.format("/", persianDigits)} تا ${filter.toDate.format("/", persianDigits)}"
                filter.fromDate != null -> "از ${filter.fromDate.format("/", persianDigits)}"
                filter.toDate != null -> "تا ${filter.toDate.format("/", persianDigits)}"
                else -> stringResource(R.string.period_all_months)
            }
            CollapsibleFilterSectionCard(
                title = stringResource(R.string.filter_date_section),
                subtitle = dateSubtitle,
                isActive = filter.fromDate != null || filter.toDate != null,
                expanded = dateExpanded,
                onToggleExpand = { dateExpanded = !dateExpanded },
                headerTag = "filter_section_date"
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    FilterChip(
                        selected = filter.isCurrentMonthRange,
                        onClick = {
                            val (start, end) = PersianDate.currentMonthRange()
                            onFilterChange(filter.copy(fromDate = start, toDate = end))
                        },
                        label = { Text(stringResource(R.string.period_current_month)) },
                        modifier = Modifier.testTag("filter_date_preset_current")
                    )
                    FilterChip(
                        selected = filter.isPreviousMonthRange,
                        onClick = {
                            val (start, end) = PersianDate.previousMonthRange()
                            onFilterChange(filter.copy(fromDate = start, toDate = end))
                        },
                        label = { Text(stringResource(R.string.period_previous_month)) },
                        modifier = Modifier.testTag("filter_date_preset_previous")
                    )
                    FilterChip(
                        selected = filter.hasNoDateRange,
                        onClick = {
                            onFilterChange(filter.copy(fromDate = null, toDate = null))
                        },
                        label = { Text(stringResource(R.string.period_all_months)) },
                        modifier = Modifier.testTag("filter_date_preset_all")
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    DateSelectorTile(
                        label = stringResource(R.string.filter_from_date),
                        date = filter.fromDate,
                        persianDigits = persianDigits,
                        onClick = { showFromDatePicker = true },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("filter_from_date_button")
                    )
                    DateSelectorTile(
                        label = stringResource(R.string.filter_to_date),
                        date = filter.toDate,
                        persianDigits = persianDigits,
                        onClick = { showToDatePicker = true },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("filter_to_date_button")
                    )
                }

                if (dateRangeInvalid) {
                    Text(
                        text = stringResource(R.string.filter_invalid_range),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            // 3. Amount Range (comma-formatted input + live auto-filter)
            val amountSubtitle = formatRangeSubtitle(
                min = filter.minAmount,
                max = filter.maxAmount,
                persianDigits = persianDigits,
                emptyLabel = stringResource(R.string.filter_section_all)
            )
            CollapsibleFilterSectionCard(
                title = stringResource(R.string.filter_amount_section),
                subtitle = amountSubtitle,
                isActive = filter.minAmount != null || filter.maxAmount != null,
                expanded = amountExpanded,
                onToggleExpand = { amountExpanded = !amountExpanded },
                headerTag = "filter_section_amount"
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = minAmountText,
                        onValueChange = { raw ->
                            val digits = Formatters.extractDigitsOnly(raw)
                            minAmountText = digits
                            onFilterChange(filter.copy(minAmount = Formatters.parseOptionalLong(digits)))
                        },
                        label = { Text(stringResource(R.string.filter_min_amount)) },
                        singleLine = true,
                        isError = amountRangeInvalid,
                        visualTransformation = numberTransformation,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("filter_min_amount_input")
                    )
                    OutlinedTextField(
                        value = maxAmountText,
                        onValueChange = { raw ->
                            val digits = Formatters.extractDigitsOnly(raw)
                            maxAmountText = digits
                            onFilterChange(filter.copy(maxAmount = Formatters.parseOptionalLong(digits)))
                        },
                        label = { Text(stringResource(R.string.filter_max_amount)) },
                        singleLine = true,
                        isError = amountRangeInvalid,
                        visualTransformation = numberTransformation,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("filter_max_amount_input")
                    )
                }
                if (amountRangeInvalid) {
                    Text(
                        text = stringResource(R.string.filter_invalid_range),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            // 4. Balance Range (comma-formatted input + live auto-filter)
            val balanceSubtitle = formatRangeSubtitle(
                min = filter.minBalance,
                max = filter.maxBalance,
                persianDigits = persianDigits,
                emptyLabel = stringResource(R.string.filter_section_all)
            )
            CollapsibleFilterSectionCard(
                title = stringResource(R.string.filter_balance_section),
                subtitle = balanceSubtitle,
                isActive = filter.minBalance != null || filter.maxBalance != null,
                expanded = balanceExpanded,
                onToggleExpand = { balanceExpanded = !balanceExpanded },
                headerTag = "filter_section_balance"
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = minBalanceText,
                        onValueChange = { raw ->
                            val digits = Formatters.extractDigitsOnly(raw)
                            minBalanceText = digits
                            onFilterChange(filter.copy(minBalance = Formatters.parseOptionalLong(digits)))
                        },
                        label = { Text(stringResource(R.string.filter_min_balance)) },
                        singleLine = true,
                        isError = balanceRangeInvalid,
                        visualTransformation = numberTransformation,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("filter_min_balance_input")
                    )
                    OutlinedTextField(
                        value = maxBalanceText,
                        onValueChange = { raw ->
                            val digits = Formatters.extractDigitsOnly(raw)
                            maxBalanceText = digits
                            onFilterChange(filter.copy(maxBalance = Formatters.parseOptionalLong(digits)))
                        },
                        label = { Text(stringResource(R.string.filter_max_balance)) },
                        singleLine = true,
                        isError = balanceRangeInvalid,
                        visualTransformation = numberTransformation,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("filter_max_balance_input")
                    )
                }
                if (balanceRangeInvalid) {
                    Text(
                        text = stringResource(R.string.filter_invalid_range),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            // 5. Message Types
            val typesSubtitle = if (filter.selectedTypes.isEmpty()) {
                stringResource(R.string.filter_section_all)
            } else {
                "${Formatters.formatNumber(filter.selectedTypes.size.toLong(), persianDigits)} مورد انتخاب شده"
            }
            CollapsibleFilterSectionCard(
                title = stringResource(R.string.filter_types_section),
                subtitle = typesSubtitle,
                isActive = filter.selectedTypes.isNotEmpty(),
                expanded = typesExpanded,
                onToggleExpand = { typesExpanded = !typesExpanded },
                headerTag = "filter_section_types"
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    allTypeChoices.forEach { typeName ->
                        val isSelected = typeName in filter.selectedTypes
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                val next = if (isSelected) {
                                    filter.selectedTypes - typeName
                                } else {
                                    filter.selectedTypes + typeName
                                }
                                onFilterChange(filter.copy(selectedTypes = next))
                            },
                            label = { Text(typeName) },
                            leadingIcon = if (isSelected) {
                                { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            } else null
                        )
                    }
                }
            }

            // 6. Banks
            if (uiState.availableBanks.isNotEmpty()) {
                val banksSubtitle = if (filter.selectedBanks.isEmpty()) {
                    "همه بانک‌ها"
                } else {
                    "${Formatters.formatNumber(filter.selectedBanks.size.toLong(), persianDigits)} بانک"
                }
                CollapsibleFilterSectionCard(
                    title = stringResource(R.string.filter_banks_section),
                    subtitle = banksSubtitle,
                    isActive = filter.selectedBanks.isNotEmpty(),
                    expanded = banksExpanded,
                    onToggleExpand = { banksExpanded = !banksExpanded },
                    headerTag = "filter_section_banks"
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        uiState.availableBanks.forEach { bank ->
                            val isSelected = bank in filter.selectedBanks
                            FilterChip(
                                selected = isSelected,
                                onClick = {
                                    val next = if (isSelected) {
                                        filter.selectedBanks - bank
                                    } else {
                                        filter.selectedBanks + bank
                                    }
                                    onFilterChange(filter.copy(selectedBanks = next))
                                },
                                label = { Text(bank) },
                                leadingIcon = if (isSelected) {
                                    { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                } else null
                            )
                        }
                    }
                }
            }

            // 7. Description Search
            val descriptionSubtitle = if (filter.searchQuery.isBlank()) {
                stringResource(R.string.filter_section_all)
            } else {
                "«${filter.searchQuery.trim()}»"
            }
            CollapsibleFilterSectionCard(
                title = stringResource(R.string.filter_description_section),
                subtitle = descriptionSubtitle,
                isActive = filter.searchQuery.isNotBlank(),
                expanded = descriptionExpanded,
                onToggleExpand = { descriptionExpanded = !descriptionExpanded },
                headerTag = "filter_section_description"
            ) {
                OutlinedTextField(
                    value = filter.searchQuery,
                    onValueChange = { onFilterChange(filter.copy(searchQuery = it)) },
                    placeholder = { Text(stringResource(R.string.filter_description_hint)) },
                    trailingIcon = {
                        if (filter.searchQuery.isNotEmpty()) {
                            IconButton(onClick = { onFilterChange(filter.copy(searchQuery = "")) }) {
                                Icon(Icons.Rounded.Close, contentDescription = "پاک کردن")
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("filter_description_input")
                )
            }

            // Reset Action
            OutlinedButton(
                onClick = {
                    minAmountText = ""
                    maxAmountText = ""
                    minBalanceText = ""
                    maxBalanceText = ""
                    onResetFilter()
                },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 20.dp)
                    .height(50.dp)
                    .testTag("filter_reset_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.RestartAlt,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.filter_reset), fontWeight = FontWeight.SemiBold)
            }
        }
    }

    if (showFromDatePicker) {
        ShamsiDatePickerDialog(
            initialDate = filter.fromDate,
            persianDigits = persianDigits,
            onDismiss = { showFromDatePicker = false },
            onClear = { onFilterChange(filter.copy(fromDate = null)) },
            onDateSelected = { onFilterChange(filter.copy(fromDate = it)) }
        )
    }

    if (showToDatePicker) {
        ShamsiDatePickerDialog(
            initialDate = filter.toDate,
            persianDigits = persianDigits,
            onDismiss = { showToDatePicker = false },
            onClear = { onFilterChange(filter.copy(toDate = null)) },
            onDateSelected = { onFilterChange(filter.copy(toDate = it)) }
        )
    }
}

private fun formatRangeSubtitle(
    min: Long?,
    max: Long?,
    persianDigits: Boolean,
    emptyLabel: String
): String = when {
    min != null && max != null ->
        "از ${Formatters.formatNumber(min, persianDigits)} تا ${Formatters.formatNumber(max, persianDigits)}"
    min != null -> "حداقل ${Formatters.formatNumber(min, persianDigits)}"
    max != null -> "حداکثر ${Formatters.formatNumber(max, persianDigits)}"
    else -> emptyLabel
}

@Composable
private fun CollapsibleFilterSectionCard(
    title: String,
    subtitle: String,
    isActive: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    headerTag: String,
    content: @Composable () -> Unit
) {
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "chevronRotation"
    )

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .clickable(onClick = onToggleExpand)
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag(headerTag),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isActive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "بستن بخش" else "باز کردن بخش",
                    tint = if (isActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier
                        .size(24.dp)
                        .rotate(chevronRotation)
                )
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    content()
                }
            }
        }
    }
}

@Composable
private fun KindChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        leadingIcon = if (selected) {
            { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
        } else null,
        modifier = Modifier.testTag(tag)
    )
}

@Composable
private fun DateSelectorTile(
    label: String,
    date: PersianDate?,
    persianDigits: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.CalendarMonth,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Column {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = date?.format("/", persianDigits) ?: stringResource(R.string.filter_select_date),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (date != null) FontWeight.Bold else FontWeight.Normal,
                    color = if (date != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
