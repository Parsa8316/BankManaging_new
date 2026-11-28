package com.bankmanaging.app.ui.scene3d

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AccountBalance
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.CreditCard
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.bankmanaging.app.R
import com.bankmanaging.app.ui.scene3d.FinancialScenes3D.drawAmbientParticles
import com.bankmanaging.app.ui.scene3d.Scene3DRenderer.drawStudioBackdrop
import com.bankmanaging.app.ui.scene3d.Scene3DRenderer.renderMesh
import com.bankmanaging.app.ui.util.Formatters
import com.bankmanaging.app.viewmodel.BankUiState
import kotlin.math.exp
import kotlin.math.roundToInt

@Composable
fun Scene3DStudioScreen(
    uiState: BankUiState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    var activeScene by rememberSaveable { mutableStateOf(Scene3DType.METALLIC_CARD) }
    var autoOrbit by rememberSaveable { mutableStateOf(true) }
    var dockExpanded by rememberSaveable { mutableStateOf(true) }

    // Target vs damped camera orbit parameters (exponential damping: 1 - exp(-k * dt))
    var targetYaw by remember { mutableFloatStateOf(0.42f) }
    var targetPitch by remember { mutableFloatStateOf(0.30f) }
    var targetDistance by remember { mutableFloatStateOf(6.1f) }

    var currentYaw by remember { mutableFloatStateOf(0.42f) }
    var currentPitch by remember { mutableFloatStateOf(0.30f) }
    var currentDistance by remember { mutableFloatStateOf(6.1f) }
    var elapsedSec by remember { mutableFloatStateOf(0f) }

    // 60fps lossless animation + exponentially damped camera loop
    LaunchedEffect(autoOrbit) {
        var lastNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastNanos == 0L) {
                    lastNanos = frameNanos
                } else {
                    val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    lastNanos = frameNanos
                    elapsedSec += dt
                    if (autoOrbit) {
                        targetYaw += dt * 0.38f
                    }
                    val damp = 1f - exp(-9f * dt)
                    currentYaw += (targetYaw - currentYaw) * damp
                    currentPitch += (targetPitch - currentPitch) * damp
                    currentDistance += (targetDistance - currentDistance) * damp
                }
            }
        }
    }

    val persianDigits = uiState.usePersianDigits
    val sceneAccent = when (activeScene) {
        Scene3DType.METALLIC_CARD -> Color(0xFF38BDF8)
        Scene3DType.EXPENSE_TOWERS -> Color(0xFFF43F5E)
        Scene3DType.BALANCE_VAULT -> if (uiState.netFlow >= 0L) Color(0xFF34D399) else Color(0xFFFB7185)
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF070D1D))
    ) {
        val viewportWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val viewportHeightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val camera = Camera3D(
            yaw = currentYaw,
            pitch = currentPitch,
            distance = currentDistance,
            fovScale = 1.22f,
            targetY = if (activeScene == Scene3DType.EXPENSE_TOWERS) 0.15f else 0.18f
        )

        val towerBuild = if (activeScene == Scene3DType.EXPENSE_TOWERS) {
            FinancialScenes3D.buildExpenseTowersScene(uiState, elapsedSec)
        } else {
            null
        }

        // Full-bleed 100% 3D Viewport Canvas
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        targetYaw -= pan.x * 0.0085f
                        targetPitch = (targetPitch + pan.y * 0.0065f).coerceIn(-0.45f, 1.05f)
                        if (zoom != 1f) {
                            targetDistance = (targetDistance / zoom).coerceIn(3.8f, 9.5f)
                        }
                    }
                }
                .testTag("scene3d_canvas")
        ) {
            drawStudioBackdrop(
                topColor = Color(0xFF070D1D),
                horizonColor = Color(0xFF101D3D),
                accentGlowColor = sceneAccent,
                camera = camera,
                floorY = -1.14f
            )

            drawAmbientParticles(
                camera = camera,
                timeSec = elapsedSec,
                accentColor = sceneAccent
            )

            val lighting = StudioLighting(
                fogColor = Color(0xFF0B142C),
                rimColor = sceneAccent
            )

            when (activeScene) {
                Scene3DType.METALLIC_CARD -> {
                    val faces = FinancialScenes3D.buildMetallicCardScene(uiState, elapsedSec)
                    renderMesh(faces, camera, lighting)
                }

                Scene3DType.EXPENSE_TOWERS -> {
                    val faces = towerBuild?.first.orEmpty()
                    renderMesh(faces, camera, lighting)
                }

                Scene3DType.BALANCE_VAULT -> {
                    val faces = FinancialScenes3D.buildBalanceVaultScene(uiState, elapsedSec)
                    renderMesh(faces, camera, lighting)
                }
            }
        }

        // Projected 3D labels hovering cleanly over each category tower
        towerBuild?.second?.forEach { anchor ->
            val projected = Scene3DRenderer.projectPoint(
                point = anchor.worldPos,
                camera = camera,
                width = viewportWidthPx,
                height = viewportHeightPx
            )
            if (projected != null) {
                val (pt, _) = projected
                if (pt.x in 24f..(viewportWidthPx - 24f) && pt.y in 120f..(viewportHeightPx - 180f)) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xCC0F172A),
                        modifier = Modifier
                            .offset {
                                IntOffset(
                                    x = (pt.x - 42.dp.toPx()).roundToInt(),
                                    y = (pt.y - 14.dp.toPx()).roundToInt()
                                )
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(anchor.accentColor)
                            )
                            Text(
                                text = "${anchor.text} ${Formatters.formatDigits(anchor.subtext, persianDigits)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Top Floating Header & Live Financial HUD (solid rgba surface, safe insets)
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = Color(0xD90F172A)
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("scene3d_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.editor_back),
                        tint = Color.White
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color(0xD90F172A)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = stringResource(R.string.scene3d_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.78f)
                    )
                    Text(
                        text = Formatters.formatToman(
                            amount = when (activeScene) {
                                Scene3DType.EXPENSE_TOWERS -> uiState.totalOutcome
                                else -> uiState.netFlow
                            },
                            persianDigits = persianDigits,
                            showSign = activeScene != Scene3DType.EXPENSE_TOWERS
                        ),
                        style = MaterialTheme.typography.titleSmall,
                        color = sceneAccent,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Surface(
                shape = CircleShape,
                color = Color(0xD90F172A)
            ) {
                IconButton(
                    onClick = {
                        targetYaw = 0.42f
                        targetPitch = 0.30f
                        targetDistance = 6.1f
                    },
                    modifier = Modifier.testTag("scene3d_reset_camera_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CenterFocusStrong,
                        contentDescription = stringResource(R.string.scene3d_reset_camera),
                        tint = Color.White
                    )
                }
            }
        }

        // Compact Collapsible Floating Control Dock (<= 15% viewport height, solid rgba surface)
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = Color(0xE60F172A),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .widthIn(max = 560.dp)
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (activeScene == Scene3DType.EXPENSE_TOWERS && uiState.expenseBreakdown.isEmpty()) {
                            stringResource(R.string.scene3d_sample_preview)
                        } else {
                            stringResource(R.string.scene3d_hint)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.72f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { autoOrbit = !autoOrbit },
                            modifier = Modifier
                                .size(36.dp)
                                .testTag("scene3d_auto_orbit_toggle")
                        ) {
                            Icon(
                                imageVector = if (autoOrbit) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = stringResource(R.string.scene3d_auto_rotate),
                                tint = sceneAccent,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        IconButton(
                            onClick = { dockExpanded = !dockExpanded },
                            modifier = Modifier
                                .size(36.dp)
                                .testTag("scene3d_toggle_dock_button")
                        ) {
                            Icon(
                                imageVector = if (dockExpanded) Icons.Rounded.ExpandMore else Icons.Rounded.ExpandLess,
                                contentDescription = stringResource(R.string.scene3d_toggle_dock),
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                AnimatedVisibility(
                    visible = dockExpanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SceneSelectorPill(
                            label = stringResource(R.string.scene3d_tab_card),
                            icon = Icons.Rounded.CreditCard,
                            selected = activeScene == Scene3DType.METALLIC_CARD,
                            accent = Color(0xFF38BDF8),
                            onClick = { activeScene = Scene3DType.METALLIC_CARD },
                            tag = "scene3d_tab_card",
                            modifier = Modifier.weight(1f)
                        )
                        SceneSelectorPill(
                            label = stringResource(R.string.scene3d_tab_towers),
                            icon = Icons.Rounded.BarChart,
                            selected = activeScene == Scene3DType.EXPENSE_TOWERS,
                            accent = Color(0xFFF43F5E),
                            onClick = { activeScene = Scene3DType.EXPENSE_TOWERS },
                            tag = "scene3d_tab_towers",
                            modifier = Modifier.weight(1f)
                        )
                        SceneSelectorPill(
                            label = stringResource(R.string.scene3d_tab_vault),
                            icon = Icons.Rounded.AccountBalance,
                            selected = activeScene == Scene3DType.BALANCE_VAULT,
                            accent = Color(0xFF34D399),
                            onClick = { activeScene = Scene3DType.BALANCE_VAULT },
                            tag = "scene3d_tab_vault",
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SceneSelectorPill(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                text = label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            )
        },
        leadingIcon = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
        },
        colors = FilterChipDefaults.filterChipColors(
            containerColor = Color(0xFF1E293B),
            labelColor = Color.White.copy(alpha = 0.85f),
            iconColor = Color.White.copy(alpha = 0.8f),
            selectedContainerColor = accent.copy(alpha = 0.24f),
            selectedLabelColor = Color.White,
            selectedLeadingIconColor = accent
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = selected,
            borderColor = Color.White.copy(alpha = 0.14f),
            selectedBorderColor = accent
        ),
        modifier = modifier.testTag(tag)
    )
}
