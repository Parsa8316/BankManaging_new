package com.bankmanaging.app.ui.scene3d

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.bankmanaging.app.viewmodel.BankUiState
import com.bankmanaging.app.viewmodel.ExpenseCategorySlice
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

enum class Scene3DType {
    METALLIC_CARD,
    EXPENSE_TOWERS,
    BALANCE_VAULT
}

data class Scene3DLabelAnchor(
    val text: String,
    val subtext: String,
    val worldPos: Vec3,
    val accentColor: Color
)

private val TowerPalette = listOf(
    Color(0xFFF43F5E), // Rose
    Color(0xFF3B82F6), // Sapphire
    Color(0xFFF59E0B), // Amber
    Color(0xFF10B981), // Emerald
    Color(0xFF8B5CF6), // Violet
    Color(0xFF06B6D4)  // Cyan
)

/**
 * Procedural multi-part composite 3D financial scenes driven by real [BankUiState] metrics.
 */
object FinancialScenes3D {

    /**
     * Scene 1: Composite 3D Metallic Bank Card + Golden EMV Chip + Contactless Halo +
     * Orbiting Income Gold Coins & Outcome Ruby Crystals above a Studio Plinth.
     */
    fun buildMetallicCardScene(
        uiState: BankUiState,
        timeSec: Float
    ): List<Face3D> {
        val builder = MeshBuilder()
        val hoverY = sin(timeSec * 1.6f) * 0.12f
        val tiltZ = sin(timeSec * 0.9f) * 0.08f
        val tiltX = cos(timeSec * 1.1f) * 0.06f

        // 1. Studio Plinth Base (multi-tier circular pedestal)
        builder.addCylinder(
            center = Vec3(0f, -1.04f, 0f),
            radiusTop = 1.95f,
            radiusBottom = 2.15f,
            height = 0.16f,
            segments = 24,
            sideMaterial = Material3D(Color(0xFF1E293B), metalness = 0.65f, roughness = 0.35f),
            capMaterial = Material3D(Color(0xFF172554), metalness = 0.45f, roughness = 0.25f)
        )
        builder.addTorusRing(
            center = Vec3(0f, -0.95f, 0f),
            majorRadius = 1.82f,
            minorRadius = 0.035f,
            majorSegments = 28,
            minorSegments = 6,
            material = Material3D(
                baseColor = Color(0xFF38BDF8),
                metalness = 0.7f,
                roughness = 0.2f,
                emissive = Color(0xFF0EA5E9),
                emissiveStrength = 0.45f
            )
        )

        // 2. Hero Composite Bank Card (Main Sapphire Alloy Body + Metallic Trim Frame)
        val cardCenter = Vec3(0f, 0.42f + hoverY, 0f)
        val cardBodyMat = Material3D(
            baseColor = Color(0xFF1D4ED8),
            metalness = 0.78f,
            roughness = 0.22f,
            edgeHighlight = Color(0xFF93C5FD).copy(alpha = 0.35f)
        )
        val cardTopMat = Material3D(
            baseColor = Color(0xFF2563EB),
            metalness = 0.82f,
            roughness = 0.18f,
            edgeHighlight = Color(0xFFBFDBFE).copy(alpha = 0.4f)
        )
        val goldMat = Material3D(
            baseColor = Color(0xFFFBBF24),
            metalness = 0.92f,
            roughness = 0.16f,
            emissive = Color(0xFFD97706),
            emissiveStrength = 0.12f
        )
        val darkMetalMat = Material3D(
            baseColor = Color(0xFF0F172A),
            metalness = 0.85f,
            roughness = 0.28f
        )
        val cyanAccentMat = Material3D(
            baseColor = Color(0xFF38BDF8),
            metalness = 0.65f,
            roughness = 0.2f,
            emissive = Color(0xFF38BDF8),
            emissiveStrength = 0.35f
        )

        // Card outer metallic bezel rim
        builder.addBox(
            center = cardCenter,
            sizeX = 2.72f,
            sizeY = 1.68f,
            sizeZ = 0.08f,
            material = darkMetalMat,
            rotX = tiltX,
            rotZ = tiltZ
        )
        // Primary Sapphire Card Face
        builder.addBox(
            center = cardCenter + Vec3(0f, 0f, 0.01f).rotateX(tiltX).rotateZ(tiltZ),
            sizeX = 2.62f,
            sizeY = 1.58f,
            sizeZ = 0.095f,
            material = cardBodyMat,
            topMaterial = cardTopMat,
            sideMaterial = cardBodyMat,
            rotX = tiltX,
            rotZ = tiltZ
        )

        // Back Magnetic Stripe (visible when orbiting behind the card!)
        val magOffset = Vec3(0f, 0.34f, -0.055f).rotateX(tiltX).rotateZ(tiltZ)
        builder.addBox(
            center = cardCenter + magOffset,
            sizeX = 2.58f,
            sizeY = 0.28f,
            sizeZ = 0.025f,
            material = darkMetalMat,
            rotX = tiltX,
            rotZ = tiltZ
        )

        // Embossed Golden EMV Chip (composite 2-part chip + inner contact plate)
        val chipOffset = Vec3(-0.76f, 0.18f, 0.065f).rotateX(tiltX).rotateZ(tiltZ)
        builder.addBox(
            center = cardCenter + chipOffset,
            sizeX = 0.44f,
            sizeY = 0.34f,
            sizeZ = 0.04f,
            material = goldMat,
            rotX = tiltX,
            rotZ = tiltZ
        )
        val chipCoreOffset = Vec3(-0.76f, 0.18f, 0.085f).rotateX(tiltX).rotateZ(tiltZ)
        builder.addBox(
            center = cardCenter + chipCoreOffset,
            sizeX = 0.20f,
            sizeY = 0.16f,
            sizeZ = 0.02f,
            material = Material3D(Color(0xFFFDE68A), metalness = 0.95f, roughness = 0.12f),
            rotX = tiltX,
            rotZ = tiltZ
        )

        // Embossed 4 Card Number Bars on front
        for (i in 0 until 4) {
            val xPos = -0.82f + i * 0.55f
            val barOffset = Vec3(xPos, -0.26f, 0.062f).rotateX(tiltX).rotateZ(tiltZ)
            builder.addBox(
                center = cardCenter + barOffset,
                sizeX = 0.38f,
                sizeY = 0.08f,
                sizeZ = 0.025f,
                material = Material3D(Color(0xFFE2E8F0), metalness = 0.85f, roughness = 0.18f),
                rotX = tiltX,
                rotZ = tiltZ
            )
        }

        // Glowing brand badge gem on top-right corner
        val badgeOffset = Vec3(0.88f, 0.44f, 0.07f).rotateX(tiltX).rotateZ(tiltZ)
        builder.addBox(
            center = cardCenter + badgeOffset,
            sizeX = 0.38f,
            sizeY = 0.22f,
            sizeZ = 0.035f,
            material = cyanAccentMat,
            rotX = tiltX,
            rotZ = tiltZ
        )

        // 3. Orbiting Composite 3D Income Gold Coins & Outcome Ruby Crystals
        val totalFlow = (uiState.totalIncome + uiState.totalOutcome).coerceAtLeast(1L)
        val incomeRatio = if (uiState.totalIncome + uiState.totalOutcome == 0L) {
            0.55f
        } else {
            (uiState.totalIncome.toFloat() / totalFlow.toFloat()).coerceIn(0.2f, 0.8f)
        }
        val incomeCoinsCount = (incomeRatio * 6f).toInt().coerceIn(2, 5)
        val outcomeGemsCount = (6 - incomeCoinsCount).coerceIn(1, 4)

        val emeraldCoinSide = Material3D(Color(0xFF059669), metalness = 0.85f, roughness = 0.20f)
        val emeraldCoinFace = Material3D(
            Color(0xFF34D399),
            metalness = 0.90f,
            roughness = 0.15f,
            emissive = Color(0xFF10B981),
            emissiveStrength = 0.15f
        )

        for (i in 0 until incomeCoinsCount) {
            val angle = timeSec * 0.65f + (i.toFloat() / incomeCoinsCount) * (2f * PI.toFloat())
            val radius = 2.05f
            val cy = -0.35f + sin(timeSec * 2f + i * 1.1f) * 0.18f + i * 0.14f
            val pos = Vec3(cos(angle) * radius, cy, sin(angle) * radius)
            // Outer beveled gold/emerald coin + embossed inner disc
            builder.addCylinder(
                center = pos,
                radiusTop = 0.24f,
                radiusBottom = 0.24f,
                height = 0.075f,
                segments = 14,
                sideMaterial = goldMat,
                capMaterial = emeraldCoinFace,
                rotX = (PI * 0.5).toFloat(),
                rotY = angle + timeSec * 1.4f
            )
            builder.addCylinder(
                center = pos,
                radiusTop = 0.14f,
                radiusBottom = 0.14f,
                height = 0.092f,
                segments = 12,
                sideMaterial = emeraldCoinSide,
                capMaterial = goldMat,
                rotX = (PI * 0.5).toFloat(),
                rotY = angle + timeSec * 1.4f
            )
        }

        val roseCrystalMat = Material3D(
            baseColor = Color(0xFFF43F5E),
            metalness = 0.72f,
            roughness = 0.16f,
            emissive = Color(0xFFE11D48),
            emissiveStrength = 0.22f
        )
        for (i in 0 until outcomeGemsCount) {
            val angle = -timeSec * 0.52f + (i.toFloat() / outcomeGemsCount) * (2f * PI.toFloat()) + 0.5f
            val radius = 1.65f
            val gy = -0.58f + cos(timeSec * 1.8f + i * 1.4f) * 0.12f
            builder.addCrystalGem(
                center = Vec3(cos(angle) * radius, gy, sin(angle) * radius),
                radiusX = 0.17f,
                radiusY = 0.28f,
                radiusZ = 0.17f,
                material = roseCrystalMat,
                rotY = timeSec * 1.2f + i
            )
        }

        return builder.faces
    }

    /**
     * Scene 2: 3D Expense Skyline — Architectural Podium & Composite Category Towers
     * driven by the user's real filtered expense categories.
     */
    fun buildExpenseTowersScene(
        uiState: BankUiState,
        timeSec: Float
    ): Pair<List<Face3D>, List<Scene3DLabelAnchor>> {
        val builder = MeshBuilder()
        val labels = mutableListOf<Scene3DLabelAnchor>()

        val slices = uiState.expenseBreakdown.ifEmpty {
            listOf(
                ExpenseCategorySlice("خرید و فروشگاه", 4_200_000L, 6, 0.36f),
                ExpenseCategorySlice("انتقال و کارت به کارت", 3_100_000L, 4, 0.27f),
                ExpenseCategorySlice("پرداخت قبض", 1_950_000L, 3, 0.17f),
                ExpenseCategorySlice("شارژ و اینترنت", 1_250_000L, 4, 0.11f),
                ExpenseCategorySlice("سایر هزینه‌ها", 1_050_000L, 2, 0.09f)
            )
        }

        val floorY = -1.12f
        // Circular multi-tiered architectural base podium
        builder.addCylinder(
            center = Vec3(0f, floorY + 0.08f, 0f),
            radiusTop = 2.35f,
            radiusBottom = 2.55f,
            height = 0.16f,
            segments = 24,
            sideMaterial = Material3D(Color(0xFF1E293B), metalness = 0.6f, roughness = 0.35f),
            capMaterial = Material3D(Color(0xFF0F172A), metalness = 0.45f, roughness = 0.28f)
        )
        builder.addTorusRing(
            center = Vec3(0f, floorY + 0.17f, 0f),
            majorRadius = 2.28f,
            minorRadius = 0.03f,
            majorSegments = 28,
            minorSegments = 6,
            material = Material3D(
                baseColor = Color(0xFF60A5FA),
                metalness = 0.8f,
                roughness = 0.2f,
                emissive = Color(0xFF3B82F6),
                emissiveStrength = 0.4f
            )
        )

        val maxAmount = slices.maxOfOrNull { it.amountToman }?.coerceAtLeast(1L) ?: 1L
        val count = slices.size.coerceAtMost(6)
        val ringRadius = if (count <= 2) 0.95f else 1.38f

        for (i in 0 until count) {
            val slice = slices[i]
            val color = TowerPalette[i % TowerPalette.size]
            val normHeight = (slice.amountToman.toFloat() / maxAmount.toFloat()).coerceIn(0.18f, 1f)
            val towerHeight = 0.55f + normHeight * 2.15f
            val angle = (i.toFloat() / count) * (2f * PI.toFloat()) - (PI * 0.25).toFloat()
            val tx = cos(angle) * ringRadius
            val tz = sin(angle) * ringRadius
            val baseTopY = floorY + 0.16f

            // Part 1: Pedestal Plinth
            builder.addBox(
                center = Vec3(tx, baseTopY + 0.07f, tz),
                sizeX = 0.68f,
                sizeY = 0.14f,
                sizeZ = 0.68f,
                material = Material3D(Color(0xFF334155), metalness = 0.7f, roughness = 0.3f),
                rotY = -angle
            )

            // Part 2: Primary Glossy Category Column
            val columnMat = Material3D(
                baseColor = color,
                metalness = 0.55f,
                roughness = 0.22f,
                edgeHighlight = Color.White.copy(alpha = 0.25f)
            )
            val columnTopMat = Material3D(
                baseColor = color,
                metalness = 0.8f,
                roughness = 0.15f,
                emissive = color,
                emissiveStrength = 0.32f
            )
            val colCenterY = baseTopY + 0.14f + towerHeight * 0.5f
            builder.addBox(
                center = Vec3(tx, colCenterY, tz),
                sizeX = 0.52f,
                sizeY = towerHeight,
                sizeZ = 0.52f,
                material = columnMat,
                topMaterial = columnTopMat,
                sideMaterial = columnMat,
                rotY = -angle
            )

            // Part 3: Floating Glowing Crown Cap hovering above each tower
            val crownY = baseTopY + 0.14f + towerHeight + 0.18f + sin(timeSec * 2.2f + i * 0.9f) * 0.06f
            builder.addCrystalGem(
                center = Vec3(tx, crownY, tz),
                radiusX = 0.14f,
                radiusY = 0.16f,
                radiusZ = 0.14f,
                material = columnTopMat,
                rotY = timeSec * 1.1f + i
            )

            labels.add(
                Scene3DLabelAnchor(
                    text = slice.category,
                    subtext = "${(slice.percentage * 100).toInt()}%",
                    worldPos = Vec3(tx, crownY + 0.32f, tz),
                    accentColor = color
                )
            )
        }

        // Center Beacon Spire
        builder.addCylinder(
            center = Vec3(0f, floorY + 0.36f, 0f),
            radiusTop = 0.22f,
            radiusBottom = 0.34f,
            height = 0.42f,
            segments = 12,
            sideMaterial = Material3D(Color(0xFF1E3A8A), metalness = 0.8f, roughness = 0.22f),
            capMaterial = Material3D(Color(0xFF38BDF8), metalness = 0.9f, roughness = 0.15f, emissive = Color(0xFF38BDF8), emissiveStrength = 0.35f)
        )

        return builder.faces to labels
    }

    /**
     * Scene 3: 3D Balance Vault & Gyroscope Core — Crystalline balance core surrounded by
     * counter-rotating metallic titanium rings & emerald/rose flow satellites.
     */
    fun buildBalanceVaultScene(
        uiState: BankUiState,
        timeSec: Float
    ): List<Face3D> {
        val builder = MeshBuilder()
        val isPositive = uiState.netFlow >= 0L
        val coreColor = if (isPositive) Color(0xFF10B981) else Color(0xFFF43F5E)
        val coreEmissive = if (isPositive) Color(0xFF34D399) else Color(0xFFFB7185)
        val center = Vec3(0f, 0.32f + sin(timeSec * 1.5f) * 0.10f, 0f)

        // 1. Studio Pedestal Ring Base
        builder.addCylinder(
            center = Vec3(0f, -1.06f, 0f),
            radiusTop = 1.65f,
            radiusBottom = 1.90f,
            height = 0.14f,
            segments = 24,
            sideMaterial = Material3D(Color(0xFF1E293B), metalness = 0.7f, roughness = 0.32f),
            capMaterial = Material3D(Color(0xFF0F172A), metalness = 0.5f, roughness = 0.25f)
        )

        // 2. Faceted Inner Crystalline Core (2 nested rotated crystals)
        builder.addCrystalGem(
            center = center,
            radiusX = 0.62f,
            radiusY = 0.82f,
            radiusZ = 0.62f,
            material = Material3D(
                baseColor = coreColor,
                metalness = 0.75f,
                roughness = 0.14f,
                emissive = coreEmissive,
                emissiveStrength = 0.32f,
                edgeHighlight = Color.White.copy(alpha = 0.35f)
            ),
            rotY = timeSec * 0.75f,
            rotX = sin(timeSec * 0.5f) * 0.2f
        )

        // 3. Outer Brushed Titanium Gyroscope Ring 1
        builder.addTorusRing(
            center = center,
            majorRadius = 1.25f,
            minorRadius = 0.085f,
            majorSegments = 26,
            minorSegments = 8,
            material = Material3D(
                baseColor = Color(0xFFCBD5E1),
                metalness = 0.92f,
                roughness = 0.18f
            ),
            rotX = timeSec * 0.65f,
            rotY = timeSec * 0.35f
        )

        // 4. Mid Golden Gyroscope Ring 2
        builder.addTorusRing(
            center = center,
            majorRadius = 1.56f,
            minorRadius = 0.065f,
            majorSegments = 28,
            minorSegments = 7,
            material = Material3D(
                baseColor = Color(0xFFFBBF24),
                metalness = 0.90f,
                roughness = 0.16f,
                emissive = Color(0xFFD97706),
                emissiveStrength = 0.15f
            ),
            rotX = -timeSec * 0.42f + 0.9f,
            rotZ = timeSec * 0.55f
        )

        // 5. Outer Sapphire Halo Ring 3
        builder.addTorusRing(
            center = center,
            majorRadius = 1.88f,
            minorRadius = 0.045f,
            majorSegments = 30,
            minorSegments = 6,
            material = Material3D(
                baseColor = Color(0xFF38BDF8),
                metalness = 0.82f,
                roughness = 0.18f,
                emissive = Color(0xFF0EA5E9),
                emissiveStrength = 0.38f
            ),
            rotY = -timeSec * 0.5f,
            rotX = 1.15f
        )

        // 6. Income & Expense Orbiting Satellites
        val sat1Angle = timeSec * 1.1f
        builder.addCrystalGem(
            center = center + Vec3(cos(sat1Angle) * 1.95f, sin(sat1Angle * 1.5f) * 0.45f, sin(sat1Angle) * 1.95f),
            radiusX = 0.16f,
            radiusY = 0.22f,
            radiusZ = 0.16f,
            material = Material3D(
                baseColor = Color(0xFF34D399),
                metalness = 0.85f,
                roughness = 0.15f,
                emissive = Color(0xFF10B981),
                emissiveStrength = 0.45f
            ),
            rotY = timeSec * 2f
        )
        val sat2Angle = sat1Angle + PI.toFloat()
        builder.addCrystalGem(
            center = center + Vec3(cos(sat2Angle) * 1.95f, -sin(sat1Angle * 1.5f) * 0.45f, sin(sat2Angle) * 1.95f),
            radiusX = 0.16f,
            radiusY = 0.22f,
            radiusZ = 0.16f,
            material = Material3D(
                baseColor = Color(0xFFFB7185),
                metalness = 0.85f,
                roughness = 0.15f,
                emissive = Color(0xFFE11D48),
                emissiveStrength = 0.45f
            ),
            rotY = -timeSec * 2f
        )

        return builder.faces
    }

    /**
     * Draws subtle floating ambient bokeh / metallic stardust particles in 3D space.
     */
    fun DrawScope.drawAmbientParticles(
        camera: Camera3D,
        timeSec: Float,
        accentColor: Color
    ) {
        for (i in 0 until 18) {
            val angle = i * 1.37f + timeSec * (0.18f + (i % 4) * 0.05f)
            val radius = 2.1f + (i % 5) * 0.42f
            val y = -0.6f + ((i * 0.37f + timeSec * 0.22f) % 2.8f)
            val pos = Vec3(cos(angle) * radius, y, sin(angle) * radius)
            val proj = Scene3DRenderer.projectPoint(pos, camera, size.width, size.height) ?: continue
            val px = proj.first
            if (px.x < -20f || px.x > size.width + 20f || px.y < -20f || px.y > size.height + 20f) continue
            val r = (14f / proj.second).coerceIn(1.5f, 4.5f)
            val alpha = (0.22f + 0.38f * ((sin(timeSec * 2f + i) + 1f) * 0.5f)).coerceIn(0.1f, 0.65f)
            drawCircle(
                color = if (i % 3 == 0) Color(0xFFFDE68A).copy(alpha = alpha) else accentColor.copy(alpha = alpha),
                radius = r,
                center = Offset(px.x, px.y)
            )
        }
    }
}
