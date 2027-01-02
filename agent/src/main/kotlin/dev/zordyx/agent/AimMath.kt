package dev.zordyx.agent

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/** Simple 3D point used by the aim math (Minecraft's Vec3d). */
data class Vec3(val x: Double, val y: Double, val z: Double)

/** One valid aim target with the data the target modes need. */
data class AimTargetInfo(
    val handle: Any,
    val name: String,
    val isPlayer: Boolean,
    val minX: Double,
    val minY: Double,
    val minZ: Double,
    val maxX: Double,
    val maxY: Double,
    val maxZ: Double,
    /** Distance from the player's eye to the closest point of the box. */
    val distance: Double,
    val armor: Int,
    val health: Float,
    val maxHealth: Float,
    val holdingWeapon: Boolean,
    val yawDelta: Float,
    val pitchDelta: Float,
    /** Angle in degrees between the current look direction and the box centre. */
    val angle: Float
) {
    /** Returns a copy whose box is grown by [amount] blocks on every side. */
    fun expanded(amount: Double): AimTargetInfo = copy(
        minX = minX - amount,
        minY = minY - amount,
        minZ = minZ - amount,
        maxX = maxX + amount,
        maxY = maxY + amount,
        maxZ = maxZ + amount
    )
}

/**
 * Pure aim math for Aim Assist and Silent Aim. Kept free of Minecraft types so
 * it can be checked without the game.
 */
object AimMath {
    /** Wraps an angle into -180..180 degrees. */
    fun wrapDegrees(degrees: Float): Float {
        var value = degrees % 360f
        if (value >= 180f) value -= 360f
        if (value < -180f) value += 360f
        return value
    }

    fun deltaYaw(fromYaw: Float, toYaw: Float): Float = wrapDegrees(toYaw - fromYaw)

    fun deltaPitch(fromPitch: Float, toPitch: Float): Float = toPitch - fromPitch

    /** Minecraft yaw/pitch that looks from [from] (the eye) to [to]. */
    fun lookAngles(from: Vec3, to: Vec3): Pair<Float, Float> {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val dz = to.z - from.z
        val horizontal = sqrt(dx * dx + dz * dz)
        val yaw = Math.toDegrees(atan2(dz, dx)).toFloat() - 90f
        val pitch = (-Math.toDegrees(atan2(dy, horizontal))).toFloat()
        return wrapDegrees(yaw) to pitch.coerceIn(-90f, 90f)
    }

    /** Unit look vector for a yaw/pitch rotation. */
    fun direction(yaw: Float, pitch: Float): Vec3 {
        val yawRad = Math.toRadians(yaw.toDouble())
        val pitchRad = Math.toRadians(pitch.toDouble())
        val cosPitch = cos(pitchRad)
        return Vec3(-sin(yawRad) * cosPitch, -sin(pitchRad), cos(yawRad) * cosPitch)
    }

    /** Total angle in degrees between two rotations. */
    fun angleBetween(yaw: Float, pitch: Float, targetYaw: Float, targetPitch: Float): Float {
        val look = direction(yaw, pitch)
        val target = direction(targetYaw, targetPitch)
        val dot = (look.x * target.x + look.y * target.y + look.z * target.z).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(dot)).toFloat()
    }

    /** Distance from [eye] to the closest point of a target box. */
    fun distanceToBox(eye: Vec3, info: AimTargetInfo): Double {
        val dx = eye.x - eye.x.coerceIn(info.minX, info.maxX)
        val dy = eye.y - eye.y.coerceIn(info.minY, info.maxY)
        val dz = eye.z - eye.z.coerceIn(info.minZ, info.maxZ)
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** Aim point: box centre or the closest point on the box to [eye]. */
    fun aimPoint(eye: Vec3, info: AimTargetInfo, closest: Boolean): Vec3 =
        if (!closest) {
            Vec3(
                (info.minX + info.maxX) * 0.5,
                (info.minY + info.maxY) * 0.5,
                (info.minZ + info.maxZ) * 0.5
            )
        } else {
            Vec3(
                eye.x.coerceIn(info.minX, info.maxX),
                eye.y.coerceIn(info.minY, info.maxY),
                eye.z.coerceIn(info.minZ, info.maxZ)
            )
        }

    /**
     * Picks the best target for the "Target Mode" setting:
     * Distance, Yaw, Armor, Threat or Health.
     */
    fun pickTarget(candidates: List<AimTargetInfo>, targetMode: String): AimTargetInfo? {
        var best: AimTargetInfo? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (candidate in candidates) {
            val score = when (targetMode) {
                "Yaw" -> -(abs(candidate.yawDelta) + abs(candidate.pitchDelta) * 0.25)
                "Armor" -> candidate.armor * 1000.0 - candidate.distance
                "Health" -> -candidate.health * 1000.0 - candidate.distance
                "Threat" -> {
                    var threat = if (candidate.holdingWeapon) 10.0 else 0.0
                    if (candidate.isPlayer) threat += 5.0
                    threat += candidate.armor * 0.5
                    threat += (candidate.maxHealth - candidate.health) * 0.25
                    threat -= candidate.distance
                    threat
                }
                else -> -candidate.distance // "Distance"
            }
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }
        return best
    }

    /**
     * Moves the current rotation toward the target rotation.
     *
     * - Simple: constant turn rate, 220 degrees per second times the speed.
     * - Adaptive: proportional step; faster when far from the target.
     * - Blatant: snaps to the target at once.
     */
    fun stepRotation(
        currentYaw: Float,
        currentPitch: Float,
        targetYaw: Float,
        targetPitch: Float,
        mode: String,
        horizontalSpeed: Float,
        verticalSpeed: Float,
        aimVertically: Boolean,
        strafeBoost: Boolean,
        dtSeconds: Float
    ): Pair<Float, Float> {
        val dt = dtSeconds.coerceIn(0f, 0.1f)
        val boost = if (strafeBoost) 1.5f else 1f
        val yawDelta = deltaYaw(currentYaw, targetYaw)
        val pitchDelta = if (aimVertically) deltaPitch(currentPitch, targetPitch) else 0f

        if (mode == "Blatant") {
            val newPitch = if (aimVertically) targetPitch else currentPitch
            return wrapDegrees(currentYaw + yawDelta) to newPitch.coerceIn(-90f, 90f)
        }

        if (mode == "Adaptive") {
            val yawGain = (1f - exp((-12f * horizontalSpeed * boost * dt).toDouble()).toFloat()).coerceIn(0f, 1f)
            val pitchGain = (1f - exp((-12f * verticalSpeed * boost * dt).toDouble()).toFloat()).coerceIn(0f, 1f)
            val newYaw = wrapDegrees(currentYaw + yawDelta * yawGain)
            val newPitch = (currentPitch + pitchDelta * pitchGain).coerceIn(-90f, 90f)
            return newYaw to newPitch
        }

        // Simple: constant turn rate in degrees per second.
        val rate = 220f
        val yawStep = rate * horizontalSpeed * boost * dt
        val pitchStep = rate * verticalSpeed * boost * dt
        val yawMove = yawDelta.coerceIn(-yawStep, yawStep)
        val pitchMove = pitchDelta.coerceIn(-pitchStep, pitchStep)
        val newYaw = wrapDegrees(currentYaw + yawMove)
        val newPitch = (currentPitch + pitchMove).coerceIn(-90f, 90f)
        return newYaw to newPitch
    }

    /** True when a held item name matches one of the Limit-to-Items choices. */
    fun itemAllowed(option: String, itemKey: String): Boolean {
        val key = itemKey.lowercase()
        return when (option) {
            "Sword" -> key.contains("sword")
            "Axe" -> key.endsWith("_axe") || key.contains(".axe")
            "Mace" -> key.contains("mace")
            "Pickaxe" -> key.contains("pickaxe")
            "Any Weapon" -> isWeaponKey(key)
            else -> true // "Disabled"
        }
    }

    /** True when a held item name matches a Break Blocks Whitelist entry. */
    fun toolAllowed(option: String, itemKey: String): Boolean {
        val key = itemKey.lowercase()
        return when (option) {
            "None" -> false
            "Pickaxe" -> key.contains("pickaxe")
            "Axe" -> key.endsWith("_axe") || key.contains(".axe")
            "Shovel" -> key.contains("shovel")
            "Sword" -> key.contains("sword")
            "Shears" -> key.contains("shears")
            "Any Tool" -> key.contains("pickaxe") || key.endsWith("_axe") || key.contains("shovel") ||
                key.contains("sword") || key.contains("shears") || key.contains("mace")
            else -> false
        }
    }

    fun isWeaponKey(itemKey: String): Boolean {
        val key = itemKey.lowercase()
        return key.contains("sword") || key.endsWith("_axe") || key.contains(".axe") ||
            key.contains("mace") || key.contains("trident") || key.contains("spear")
    }

    /** Maps the "Target Settings" dropdown text to players / mobs / animals flags. */
    fun targetFlags(option: String): Triple<Boolean, Boolean, Boolean> = when (option) {
        "Players" -> Triple(true, false, false)
        "Players, Mobs" -> Triple(true, true, false)
        "Players, Animals" -> Triple(true, false, true)
        "Mobs, Animals" -> Triple(false, true, true)
        else -> Triple(true, true, true) // "Players, Mobs, Animals"
    }
}
