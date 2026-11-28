package com.bankmanaging.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PieChart
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bankmanaging.app.R
import com.bankmanaging.app.ui.util.Formatters
import com.bankmanaging.app.viewmodel.ExpenseCategorySlice
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

private val ChartPalette = listOf(
    Color(0xFFE11D48), // Rose
    Color(0xFF2563EB), // Sapphire
    Color(0xFFD97706), // Amber
    Color(0xFF059669), // Emerald
    Color(0xFF7C3AED), // Violet
    Color(0xFF0891B2), // Cyan
    Color(0xFF64748B)  // Slate
)

@Composable
fun ExpensePieChartCard(
    slices: List<ExpenseCategorySlice>,
    totalOutcome: Long,
    persianDigits: Boolean,
    modifier: Modifier = Modifier
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    var selectedIndex by remember { mutableIntStateOf(-1) }

    LaunchedEffect(slices) {
        if (selectedIndex >= slices.size) {
            selectedIndex = -1
        }
    }

    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "pieChartChevron"
    )

    val sweepProgress by animateFloatAsState(
        targetValue = if (expanded && slices.isNotEmpty()) 1f else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = "pieSweepProgress"
    )

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = modifier
            .fillMaxWidth()
            .testTag("dashboard_expense_pie_chart_card")
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("dashboard_expense_pie_chart_header"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PieChart,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Column {
                        Text(
                            text = stringResource(R.string.chart_expense_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (slices.isNotEmpty()) {
                                stringResource(
                                    R.string.chart_category_count,
                                    Formatters.formatNumber(slices.size.toLong(), persianDigits)
                                )
                            } else {
                                stringResource(R.string.chart_expense_subtitle)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "بستن نمودار" else "باز کردن نمودار",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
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
                if (slices.isEmpty() || totalOutcome <= 0L) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.chart_empty_state),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                            )
                        }
                    }
                } else {
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                    ) {
                        val isWide = maxWidth >= 460.dp
                        if (isWide) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                InteractiveDonutChart(
                                    slices = slices,
                                    totalOutcome = totalOutcome,
                                    selectedIndex = selectedIndex,
                                    sweepProgress = sweepProgress,
                                    persianDigits = persianDigits,
                                    onSelectSlice = { idx ->
                                        selectedIndex = if (selectedIndex == idx) -1 else idx
                                    },
                                    modifier = Modifier.size(196.dp)
                                )
                                ExpenseLegendList(
                                    slices = slices,
                                    selectedIndex = selectedIndex,
                                    persianDigits = persianDigits,
                                    onSelectSlice = { idx ->
                                        selectedIndex = if (selectedIndex == idx) -1 else idx
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        } else {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                InteractiveDonutChart(
                                    slices = slices,
                                    totalOutcome = totalOutcome,
                                    selectedIndex = selectedIndex,
                                    sweepProgress = sweepProgress,
                                    persianDigits = persianDigits,
                                    onSelectSlice = { idx ->
                                        selectedIndex = if (selectedIndex == idx) -1 else idx
                                    },
                                    modifier = Modifier.size(196.dp)
                                )
                                ExpenseLegendList(
                                    slices = slices,
                                    selectedIndex = selectedIndex,
                                    persianDigits = persianDigits,
                                    onSelectSlice = { idx ->
                                        selectedIndex = if (selectedIndex == idx) -1 else idx
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InteractiveDonutChart(
    slices: List<ExpenseCategorySlice>,
    totalOutcome: Long,
    selectedIndex: Int,
    sweepProgress: Float,
    persianDigits: Boolean,
    onSelectSlice: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val trackColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    val selectedSlice = slices.getOrNull(selectedIndex)
    val selectedColor = if (selectedIndex >= 0) {
        ChartPalette[selectedIndex % ChartPalette.size]
    } else {
        MaterialTheme.colorScheme.primary
    }

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(slices) {
                    detectTapGestures { tapOffset ->
                        val centerX = size.width / 2f
                        val centerY = size.height / 2f
                        val dx = tapOffset.x - centerX
                        val dy = tapOffset.y - centerY
                        val radius = minOf(size.width, size.height) / 2f
                        val distance = hypot(dx, dy)

                        // Tap inside inner hole clears selection
                        if (distance < radius * 0.48f) {
                            if (selectedIndex != -1) onSelectSlice(selectedIndex)
                            return@detectTapGestures
                        }
                        if (distance > radius) return@detectTapGestures

                        // Convert atan2 angle to [0, 360) starting at -90 deg (12 o'clock)
                        var angle = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI).toFloat()
                        angle = (angle + 90f + 360f) % 360f

                        var cumulative = 0f
                        for (i in slices.indices) {
                            val sweep = slices[i].percentage * 360f
                            if (angle >= cumulative && angle < cumulative + sweep) {
                                onSelectSlice(i)
                                return@detectTapGestures
                            }
                            cumulative += sweep
                        }
                    }
                }
        ) {
            val minDim = size.minDimension
            val baseStrokeWidth = minDim * 0.16f
            val selectedStrokeWidth = minDim * 0.21f
            val padding = selectedStrokeWidth / 2f + 4f
            val diameter = (minDim - padding * 2f).coerceAtLeast(1f)
            val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
            val arcSize = Size(diameter, diameter)

            // Subtle background ring
            drawArc(
                color = trackColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = baseStrokeWidth)
            )

            val gapDegrees = if (slices.size > 1) 2.2f else 0f
            var currentStart = -90f

            slices.forEachIndexed { index, slice ->
                val rawSweep = slice.percentage * 360f * sweepProgress
                val adjustedSweep = (rawSweep - gapDegrees).coerceAtLeast(if (rawSweep > 0f) 1.5f else 0f)
                val isSelected = index == selectedIndex
                val isDimmed = selectedIndex != -1 && !isSelected
                val baseColor = ChartPalette[index % ChartPalette.size]
                val sliceColor = if (isDimmed) baseColor.copy(alpha = 0.30f) else baseColor

                drawArc(
                    color = sliceColor,
                    startAngle = currentStart + gapDegrees / 2f,
                    sweepAngle = adjustedSweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(
                        width = if (isSelected) selectedStrokeWidth else baseStrokeWidth,
                        cap = StrokeCap.Butt
                    )
                )
                currentStart += rawSweep
            }
        }

        // Center readout inside the donut
        Column(
            modifier = Modifier
                .fillMaxWidth(0.58f)
                .padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (selectedSlice != null) {
                Text(
                    text = selectedSlice.category,
                    style = MaterialTheme.typography.labelSmall,
                    color = selectedColor,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = Formatters.formatNumber(selectedSlice.amountToman, persianDigits),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val pct = (selectedSlice.percentage * 100f).roundToInt()
                Text(
                    text = "${Formatters.formatDigits(pct.toString(), persianDigits)}٪ • تومان",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            } else {
                Text(
                    text = stringResource(R.string.chart_total_expense),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                Text(
                    text = Formatters.formatNumber(totalOutcome, persianDigits),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(R.string.dashboard_currency_toman),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ExpenseLegendList(
    slices: List<ExpenseCategorySlice>,
    selectedIndex: Int,
    persianDigits: Boolean,
    onSelectSlice: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        slices.forEachIndexed { index, slice ->
            val color = ChartPalette[index % ChartPalette.size]
            val isSelected = index == selectedIndex
            val pct = (slice.percentage * 100f).roundToInt()

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (isSelected) {
                    color.copy(alpha = 0.14f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onSelectSlice(index) }
                    .testTag("chart_legend_item_$index")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(color)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = slice.category,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = stringResource(
                                    R.string.chart_tx_count_short,
                                    Formatters.formatNumber(slice.count.toLong(), persianDigits)
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(Modifier.width(8.dp))

                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = Formatters.formatToman(slice.amountToman, persianDigits),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1
                        )
                        Text(
                            text = "${Formatters.formatDigits(pct.toString(), persianDigits)}٪",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = color
                        )
                    }
                }
            }
        }
    }
}
