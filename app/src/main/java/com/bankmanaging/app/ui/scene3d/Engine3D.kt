package com.bankmanaging.app.ui.scene3d

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lightweight real-time 3D math, PBR-inspired studio lighting, composite procedural
 * mesh builders, and depth-sorted Canvas rasterizer for 60fps native Android 3D scenes.
 */
data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)

    fun dot(o: Vec3): Float = x * o.x + y * o.y + z * o.z

    fun cross(o: Vec3): Vec3 = Vec3(
        y * o.z - z * o.y,
        z * o.x - x * o.z,
        x * o.y - y * o.x
    )

    fun length(): Float = sqrt(x * x + y * y + z * z)

    fun normalized(): Vec3 {
        val len = length()
        return if (len > 1e-5f) Vec3(x / len, y / len, z / len) else Vec3(0f, 1f, 0f)
    }

    fun rotateX(rad: Float): Vec3 {
        val c = cos(rad)
        val s = sin(rad)
        return Vec3(x, y * c - z * s, y * s + z * c)
    }

    fun rotateY(rad: Float): Vec3 {
        val c = cos(rad)
        val s = sin(rad)
        return Vec3(x * c + z * s, y, -x * s + z * c)
    }

    fun rotateZ(rad: Float): Vec3 {
        val c = cos(rad)
        val s = sin(rad)
        return Vec3(x * c - y * s, x * s + y * c, z)
    }
}

data class Material3D(
    val baseColor: Color,
    val metalness: Float = 0.35f,
    val roughness: Float = 0.35f,
    val emissive: Color = Color.Transparent,
    val emissiveStrength: Float = 0f,
    val alpha: Float = 1f,
    val edgeHighlight: Color? = null
)

data class Face3D(
    val p0: Vec3,
    val p1: Vec3,
    val p2: Vec3,
    val p3: Vec3? = null, // null = triangle, non-null = quad
    val material: Material3D,
    val doubleSided: Boolean = false
)

data class Camera3D(
    val yaw: Float = 0.45f,
    val pitch: Float = 0.32f,
    val distance: Float = 6.2f,
    val fovScale: Float = 1.25f,
    val targetY: Float = 0.35f
)

data class StudioLighting(
    val keyDir: Vec3 = Vec3(0.55f, 0.85f, 0.65f).normalized(),
    val keyColor: Color = Color(0xFFFFF5E4),      // Warm studio key
    val skyFillColor: Color = Color(0xFF7DD3FC),  // Cool sky hemisphere fill
    val groundBounceColor: Color = Color(0xFF1E293B),
    val rimDir: Vec3 = Vec3(-0.7f, 0.4f, -0.8f).normalized(),
    val rimColor: Color = Color(0xFF38BDF8),
    val fogColor: Color = Color(0xFF0A1124)
)

class MeshBuilder {
    val faces = ArrayList<Face3D>(256)

    fun addQuad(
        a: Vec3, b: Vec3, c: Vec3, d: Vec3,
        material: Material3D,
        doubleSided: Boolean = false
    ) {
        faces.add(Face3D(a, b, c, d, material, doubleSided))
    }

    fun addTri(
        a: Vec3, b: Vec3, c: Vec3,
        material: Material3D,
        doubleSided: Boolean = false
    ) {
        faces.add(Face3D(a, b, c, null, material, doubleSided))
    }

    /**
     * Adds an oriented 3D rectangular prism (box) centered at [center] with optional rotation.
     */
    fun addBox(
        center: Vec3,
        sizeX: Float,
        sizeY: Float,
        sizeZ: Float,
        material: Material3D,
        rotX: Float = 0f,
        rotY: Float = 0f,
        rotZ: Float = 0f,
        topMaterial: Material3D = material,
        sideMaterial: Material3D = material
    ) {
        val hx = sizeX * 0.5f
        val hy = sizeY * 0.5f
        val hz = sizeZ * 0.5f

        fun transform(v: Vec3): Vec3 {
            var p = v
            if (rotX != 0f) p = p.rotateX(rotX)
            if (rotY != 0f) p = p.rotateY(rotY)
            if (rotZ != 0f) p = p.rotateZ(rotZ)
            return p + center
        }

        val v000 = transform(Vec3(-hx, -hy, -hz))
        val v100 = transform(Vec3(hx, -hy, -hz))
        val v110 = transform(Vec3(hx, hy, -hz))
        val v010 = transform(Vec3(-hx, hy, -hz))
        val v001 = transform(Vec3(-hx, -hy, hz))
        val v101 = transform(Vec3(hx, -hy, hz))
        val v111 = transform(Vec3(hx, hy, hz))
        val v011 = transform(Vec3(-hx, hy, hz))

        // Front (+Z)
        addQuad(v001, v101, v111, v011, sideMaterial)
        // Back (-Z)
        addQuad(v100, v000, v010, v110, sideMaterial)
        // Right (+X)
        addQuad(v101, v100, v110, v111, sideMaterial)
        // Left (-X)
        addQuad(v000, v001, v011, v010, sideMaterial)
        // Top (+Y)
        addQuad(v011, v111, v110, v010, topMaterial)
        // Bottom (-Y)
        addQuad(v000, v100, v101, v001, material)
    }

    /**
     * Adds an extruded cylinder / coin / column with distinct top & rim materials.
     */
    fun addCylinder(
        center: Vec3,
        radiusTop: Float,
        radiusBottom: Float,
        height: Float,
        segments: Int,
        sideMaterial: Material3D,
        capMaterial: Material3D = sideMaterial,
        rotX: Float = 0f,
        rotY: Float = 0f,
        rotZ: Float = 0f
    ) {
        val hy = height * 0.5f

        fun transform(v: Vec3): Vec3 {
            var p = v
            if (rotX != 0f) p = p.rotateX(rotX)
            if (rotY != 0f) p = p.rotateY(rotY)
            if (rotZ != 0f) p = p.rotateZ(rotZ)
            return p + center
        }

        val topCenter = transform(Vec3(0f, hy, 0f))
        val botCenter = transform(Vec3(0f, -hy, 0f))
        val step = (2.0 * PI / segments).toFloat()

        val topRing = Array(segments) { i ->
            val a = i * step
            transform(Vec3(cos(a) * radiusTop, hy, sin(a) * radiusTop))
        }
        val botRing = Array(segments) { i ->
            val a = i * step
            transform(Vec3(cos(a) * radiusBottom, -hy, sin(a) * radiusBottom))
        }

        for (i in 0 until segments) {
            val next = (i + 1) % segments
            // Side quad (CCW outward)
            addQuad(botRing[i], botRing[next], topRing[next], topRing[i], sideMaterial)
            // Top cap
            addTri(topCenter, topRing[next], topRing[i], capMaterial)
            // Bottom cap
            addTri(botCenter, botRing[i], botRing[next], capMaterial)
        }
    }

    /**
     * Adds a composite 3D torus ring (gyroscope / halo / orbital ring).
     */
    fun addTorusRing(
        center: Vec3,
        majorRadius: Float,
        minorRadius: Float,
        majorSegments: Int,
        minorSegments: Int,
        material: Material3D,
        rotX: Float = 0f,
        rotY: Float = 0f,
        rotZ: Float = 0f
    ) {
        fun transform(v: Vec3): Vec3 {
            var p = v
            if (rotX != 0f) p = p.rotateX(rotX)
            if (rotY != 0f) p = p.rotateY(rotY)
            if (rotZ != 0f) p = p.rotateZ(rotZ)
            return p + center
        }

        val grid = Array(majorSegments) { i ->
            val u = (i.toFloat() / majorSegments) * (2f * PI.toFloat())
            val cu = cos(u)
            val su = sin(u)
            Array(minorSegments) { j ->
                val v = (j.toFloat() / minorSegments) * (2f * PI.toFloat())
                val r = majorRadius + minorRadius * cos(v)
                val y = minorRadius * sin(v)
                transform(Vec3(r * cu, y, r * su))
            }
        }

        for (i in 0 until majorSegments) {
            val ni = (i + 1) % majorSegments
            for (j in 0 until minorSegments) {
                val nj = (j + 1) % minorSegments
                addQuad(grid[i][j], grid[ni][j], grid[ni][nj], grid[i][nj], material)
            }
        }
    }

    /**
     * Adds a faceted 3D octahedral crystal / gem.
     */
    fun addCrystalGem(
        center: Vec3,
        radiusX: Float,
        radiusY: Float,
        radiusZ: Float,
        material: Material3D,
        rotX: Float = 0f,
        rotY: Float = 0f,
        rotZ: Float = 0f
    ) {
        fun transform(v: Vec3): Vec3 {
            var p = v
            if (rotX != 0f) p = p.rotateX(rotX)
            if (rotY != 0f) p = p.rotateY(rotY)
            if (rotZ != 0f) p = p.rotateZ(rotZ)
            return p + center
        }

        val top = transform(Vec3(0f, radiusY, 0f))
        val bot = transform(Vec3(0f, -radiusY, 0f))
        val ring = Array(6) { i ->
            val a = (i.toFloat() / 6f) * (2f * PI.toFloat())
            transform(Vec3(cos(a) * radiusX, 0f, sin(a) * radiusZ))
        }

        for (i in 0 until 6) {
            val next = (i + 1) % 6
            addTri(top, ring[next], ring[i], material)
            addTri(bot, ring[i], ring[next], material)
        }
    }
}

private class ProjectedFace(
    var x0: Float = 0f, var y0: Float = 0f,
    var x1: Float = 0f, var y1: Float = 0f,
    var x2: Float = 0f, var y2: Float = 0f,
    var x3: Float = 0f, var y3: Float = 0f,
    var isQuad: Boolean = false,
    var depth: Float = 0f,
    var fillColor: Color = Color.Transparent,
    var edgeColor: Color? = null
)

/**
 * Renders depth-sorted, studio-lit 3D geometry onto a Compose [DrawScope]
 * with perspective projection, Blinn-Phong specular sheen, rim glow, and distance fog.
 */
object Scene3DRenderer {

    fun projectPoint(
        point: Vec3,
        camera: Camera3D,
        width: Float,
        height: Float
    ): Pair<Offset, Float>? {
        val shifted = Vec3(point.x, point.y - camera.targetY, point.z)
        val camSpace = shifted.rotateY(-camera.yaw).rotateX(-camera.pitch)
        val zCam = camera.distance - camSpace.z
        if (zCam <= 0.35f) return null
        val focal = min(width, height) * camera.fovScale
        val sx = width * 0.5f + (camSpace.x * focal) / zCam
        val sy = height * 0.5f - (camSpace.y * focal) / zCam
        return Offset(sx, sy) to zCam
    }

    fun DrawScope.drawStudioBackdrop(
        topColor: Color,
        horizonColor: Color,
        accentGlowColor: Color,
        camera: Camera3D,
        floorY: Float = -1.15f
    ) {
        // Vertical studio atmosphere gradient
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(topColor, horizonColor, topColor.copy(alpha = 0.96f))
            )
        )

        // Ambient studio rim spotlight glow
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    accentGlowColor.copy(alpha = 0.28f),
                    accentGlowColor.copy(alpha = 0.08f),
                    Color.Transparent
                ),
                center = Offset(size.width * 0.5f, size.height * 0.44f),
                radius = size.minDimension * 0.68f
            ),
            radius = size.minDimension * 0.68f,
            center = Offset(size.width * 0.5f, size.height * 0.44f)
        )

        // Perspective studio floor grid + concentric plinth rings
        val gridExtent = 3.8f
        val gridSteps = 8
        val stepSize = (gridExtent * 2f) / gridSteps
        val gridColor = Color.White.copy(alpha = 0.08f)

        for (i in 0..gridSteps) {
            val coord = -gridExtent + i * stepSize
            val p1 = projectPoint(Vec3(coord, floorY, -gridExtent), camera, size.width, size.height)
            val p2 = projectPoint(Vec3(coord, floorY, gridExtent), camera, size.width, size.height)
            if (p1 != null && p2 != null) {
                drawLine(color = gridColor, start = p1.first, end = p2.first, strokeWidth = 1.2f)
            }
            val p3 = projectPoint(Vec3(-gridExtent, floorY, coord), camera, size.width, size.height)
            val p4 = projectPoint(Vec3(gridExtent, floorY, coord), camera, size.width, size.height)
            if (p3 != null && p4 != null) {
                drawLine(color = gridColor, start = p3.first, end = p4.first, strokeWidth = 1.2f)
            }
        }

        // Soft radial contact shadow directly beneath the hero subject
        val floorCenter = projectPoint(Vec3(0f, floorY, 0f), camera, size.width, size.height)
        if (floorCenter != null) {
            val shadowRadius = (size.minDimension * 0.34f / (floorCenter.second / 5.5f)).coerceIn(48f, size.width * 0.55f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color.Black.copy(alpha = 0.48f),
                        Color.Black.copy(alpha = 0.18f),
                        Color.Transparent
                    ),
                    center = floorCenter.first,
                    radius = shadowRadius
                ),
                radius = shadowRadius,
                center = floorCenter.first
            )
        }
    }

    fun DrawScope.renderMesh(
        faces: List<Face3D>,
        camera: Camera3D,
        lighting: StudioLighting = StudioLighting()
    ) {
        val width = size.width
        val height = size.height
        if (width <= 1f || height <= 1f || faces.isEmpty()) return

        val focal = min(width, height) * camera.fovScale
        val halfW = width * 0.5f
        val halfH = height * 0.5f

        val cosYaw = cos(-camera.yaw)
        val sinYaw = sin(-camera.yaw)
        val cosPitch = cos(-camera.pitch)
        val sinPitch = sin(-camera.pitch)

        fun toCamSpace(v: Vec3): Vec3 {
            val dy = v.y - camera.targetY
            val rx = v.x * cosYaw + v.z * sinYaw
            val rz = -v.x * sinYaw + v.z * cosYaw
            val ry = dy * cosPitch - rz * sinPitch
            val fz = dy * sinPitch + rz * cosPitch
            return Vec3(rx, ry, fz)
        }

        // Camera position in world space (for specular & Fresnel)
        val camWorld = Vec3(0f, 0f, camera.distance)
            .rotateX(camera.pitch)
            .rotateY(camera.yaw) + Vec3(0f, camera.targetY, 0f)

        val projected = ArrayList<ProjectedFace>(faces.size)

        for (i in faces.indices) {
            val face = faces[i]
            val c0 = toCamSpace(face.p0)
            val c1 = toCamSpace(face.p1)
            val c2 = toCamSpace(face.p2)
            val c3 = face.p3?.let { toCamSpace(it) }

            val z0 = camera.distance - c0.z
            val z1 = camera.distance - c1.z
            val z2 = camera.distance - c2.z
            val z3 = if (c3 != null) camera.distance - c3.z else z2

            if (z0 <= 0.35f || z1 <= 0.35f || z2 <= 0.35f || z3 <= 0.35f) continue

            val sx0 = halfW + (c0.x * focal) / z0
            val sy0 = halfH - (c0.y * focal) / z0
            val sx1 = halfW + (c1.x * focal) / z1
            val sy1 = halfH - (c1.y * focal) / z1
            val sx2 = halfW + (c2.x * focal) / z2
            val sy2 = halfH - (c2.y * focal) / z2

            // Screen-space backface culling (Y grows downward on Canvas)
            val cross2d = (sx1 - sx0) * (sy2 - sy0) - (sy1 - sy0) * (sx2 - sx0)
            if (!face.doubleSided && cross2d > 0f) continue

            // World-space surface normal & centroid for studio PBR-style shading
            val e1 = face.p1 - face.p0
            val e2 = face.p2 - face.p0
            var normal = e1.cross(e2).normalized()
            if (face.doubleSided && cross2d > 0f) {
                normal = normal * -1f
            }

            val centroid = if (face.p3 != null) {
                (face.p0 + face.p1 + face.p2 + face.p3) * 0.25f
            } else {
                (face.p0 + face.p1 + face.p2) * (1f / 3f)
            }

            val viewDir = (camWorld - centroid).normalized()
            val shaded = shadeFace(face.material, normal, viewDir, lighting)

            val avgDepth = if (c3 != null) {
                (z0 + z1 + z2 + z3) * 0.25f
            } else {
                (z0 + z1 + z2) / 3f
            }

            // Subtle atmospheric depth fog
            val fogFactor = ((avgDepth - (camera.distance + 1.5f)) / 9f).coerceIn(0f, 0.55f)
            val finalColor = lerp(shaded, lighting.fogColor, fogFactor)
                .copy(alpha = face.material.alpha)

            val sx3: Float
            val sy3: Float
            if (c3 != null) {
                sx3 = halfW + (c3.x * focal) / z3
                sy3 = halfH - (c3.y * focal) / z3
            } else {
                sx3 = 0f
                sy3 = 0f
            }

            projected.add(
                ProjectedFace(
                    x0 = sx0, y0 = sy0,
                    x1 = sx1, y1 = sy1,
                    x2 = sx2, y2 = sy2,
                    x3 = sx3, y3 = sy3,
                    isQuad = c3 != null,
                    depth = avgDepth,
                    fillColor = finalColor,
                    edgeColor = face.material.edgeHighlight
                )
            )
        }

        // Painter's algorithm: draw farthest faces first
        projected.sortByDescending { it.depth }

        val path = Path()
        for (i in projected.indices) {
            val pf = projected[i]
            path.reset()
            path.moveTo(pf.x0, pf.y0)
            path.lineTo(pf.x1, pf.y1)
            path.lineTo(pf.x2, pf.y2)
            if (pf.isQuad) {
                path.lineTo(pf.x3, pf.y3)
            }
            path.close()
            drawPath(path = path, color = pf.fillColor)
            val edge = pf.edgeColor
            if (edge != null) {
                drawPath(
                    path = path,
                    color = edge,
                    style = Stroke(width = 1.1f, cap = StrokeCap.Round)
                )
            }
        }
    }

    private fun shadeFace(
        mat: Material3D,
        normal: Vec3,
        viewDir: Vec3,
        light: StudioLighting
    ): Color {
        // Hemisphere ambient fill (sky vs ground bounce)
        val hemi = (normal.y * 0.5f + 0.5f).coerceIn(0f, 1f)
        val ambientR = light.groundBounceColor.red * (1f - hemi) + light.skyFillColor.red * hemi
        val ambientG = light.groundBounceColor.green * (1f - hemi) + light.skyFillColor.green * hemi
        val ambientB = light.groundBounceColor.blue * (1f - hemi) + light.skyFillColor.blue * hemi

        // Warm directional key diffuse
        val ndotl = max(0f, normal.dot(light.keyDir))
        val diffuseStrength = (0.34f + ndotl * 0.72f) * (1f - mat.metalness * 0.25f)

        // Blinn-Phong studio specular reflection
        val halfVec = (light.keyDir + viewDir).normalized()
        val ndoth = max(0f, normal.dot(halfVec))
        val shininess = (1f - mat.roughness).coerceIn(0.08f, 0.96f) * 48f + 6f
        val specIntensity = ndoth.pow(shininess) * (0.28f + mat.metalness * 0.85f)

        // Fresnel studio rim light
        val ndotv = max(0f, normal.dot(viewDir))
        val fresnel = (1f - ndotv).pow(2.4f) * (0.22f + mat.metalness * 0.45f)
        val rimBoost = max(0f, normal.dot(light.rimDir)) * 0.35f + fresnel

        val specR = mat.baseColor.red * mat.metalness + light.keyColor.red * (1f - mat.metalness * 0.5f)
        val specG = mat.baseColor.green * mat.metalness + light.keyColor.green * (1f - mat.metalness * 0.5f)
        val specB = mat.baseColor.blue * mat.metalness + light.keyColor.blue * (1f - mat.metalness * 0.5f)

        val r = (mat.baseColor.red * (diffuseStrength + ambientR * 0.38f) +
            specR * specIntensity +
            light.rimColor.red * rimBoost * 0.45f +
            mat.emissive.red * mat.emissiveStrength).coerceIn(0f, 1f)

        val g = (mat.baseColor.green * (diffuseStrength + ambientG * 0.38f) +
            specG * specIntensity +
            light.rimColor.green * rimBoost * 0.45f +
            mat.emissive.green * mat.emissiveStrength).coerceIn(0f, 1f)

        val b = (mat.baseColor.blue * (diffuseStrength + ambientB * 0.38f) +
            specB * specIntensity +
            light.rimColor.blue * rimBoost * 0.45f +
            mat.emissive.blue * mat.emissiveStrength).coerceIn(0f, 1f)

        return Color(r, g, b, mat.alpha)
    }
}
