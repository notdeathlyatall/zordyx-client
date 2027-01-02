package dev.zordyx.agent

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

/** Bounding box of an entity (Minecraft's Box fields). */
data class BoxData(
    val minX: Double,
    val minY: Double,
    val minZ: Double,
    val maxX: Double,
    val maxY: Double,
    val maxZ: Double
)

/**
 * Reflection bridge to Minecraft 1.21.11 running on Fabric (intermediary
 * runtime names, e.g. `net/minecraft/class_1297` = Entity). All classes are
 * loaded through the game's class loader so no Minecraft classes are linked
 * at compile time and nothing breaks when the game updates its mappings.
 *
 * Every lookup is wrapped: if a member is missing the bridge stays usable for
 * the rest of the features and logs the problem once.
 */
class McBridge(private val loader: ClassLoader) {
    private fun cls(name: String): Class<*>? =
        try {
            loader.loadClass(name)
        } catch (error: Throwable) {
            ZordyxAgent.log("Minecraft class not found: $name (${error.javaClass.simpleName})")
            null
        }

    private val mcClass = cls("net.minecraft.class_310")            // MinecraftClient
    private val entityClass = cls("net.minecraft.class_1297")       // Entity
    private val livingClass = cls("net.minecraft.class_1309")       // LivingEntity
    private val playerClass = cls("net.minecraft.class_1657")       // PlayerEntity
    private val clientPlayerClass = cls("net.minecraft.class_746")  // ClientPlayerEntity
    private val animalClass = cls("net.minecraft.class_1429")       // AnimalEntity
    private val worldClass = cls("net.minecraft.class_638")         // ClientWorld
    private val interactionClass = cls("net.minecraft.class_636")   // ClientPlayerInteractionManager
    private val packetClass = cls("net.minecraft.class_2596")       // Packet
    private val lookPacketClass = cls("net.minecraft.class_2828\$class_2831") // PlayerMoveC2SPacket.LookAndOnGround
    private val handClass = cls("net.minecraft.class_1268")         // Hand
    private val inputClass = cls("net.minecraft.class_744")         // client.input.Input
    private val playerInputClass = cls("net.minecraft.class_10185") // PlayerInput
    private val vec2fClass = cls("net.minecraft.class_241")         // Vec2f
    private val vec3dClass = cls("net.minecraft.class_243")         // Vec3d
    private val itemStackClass = cls("net.minecraft.class_1799")    // ItemStack
    private val itemClass = cls("net.minecraft.class_1792")         // Item
    private val optionsClass = cls("net.minecraft.class_315")       // GameOptions

    val available: Boolean = mcClass != null && entityClass != null && clientPlayerClass != null &&
        playerClass != null && worldClass != null

    // ---- MinecraftClient fields / methods ----
    private val fMcPlayer = field(mcClass, "field_1724")
    private val fMcWorld = field(mcClass, "field_1687")
    private val fMcInteraction = field(mcClass, "field_1761")
    private val fMcOptions = field(mcClass, "field_1690")
    private val fMcScreen = field(mcClass, "field_1755")
    private val mMcGetInstance = method(mcClass, "method_1551")

    // ---- Entity fields / methods ----
    private val fYaw = field(entityClass, "field_6031")
    private val fPitch = field(entityClass, "field_5965")
    private val fLastYaw = field(entityClass, "field_5982")
    private val fLastPitch = field(entityClass, "field_6004")
    private val fBoundingBox = field(entityClass, "field_6005")
    private val fOnGround = field(entityClass, "field_5952")

    private val mGetX = method(entityClass, "method_23317")
    private val mGetY = method(entityClass, "method_23318")
    private val mGetZ = method(entityClass, "method_23321")
    private val mGetEyePos = method(entityClass, "method_33571")
    private val mGetEyeY = method(entityClass, "method_23320")
    private val mIsAlive = method(entityClass, "method_5805")
    private val mIsSpectator = method(entityClass, "method_7325")
    private val mIsSprinting = method(entityClass, "method_5624")
    private val mSetSprinting = method(entityClass, "method_5728", java.lang.Boolean.TYPE)

    // ---- LivingEntity ----
    private val mGetHealth = method(livingClass, "method_6032")
    private val mGetMaxHealth = method(livingClass, "method_6063")
    private val mGetArmor = method(livingClass, "method_6096")
    private val mIsDead = method(livingClass, "method_29504")
    private val mGetMainHandStack = method(livingClass, "method_6047")
    private val mGetOffHandStack = method(livingClass, "method_6079")
    private val mSwingHand = if (handClass != null) method(livingClass, "method_6104", handClass) else null
    private val fHandMainHand = field(handClass, "field_5808")

    // ---- PlayerEntity ----
    private val mGetGameProfile = method(playerClass, "method_7334")
    private val mAttackCooldown = method(playerClass, "method_7261", java.lang.Float.TYPE)
    private val mResetAttack = method(playerClass, "method_75203")
    private val mInteractionRange = method(playerClass, "method_55755")

    // ---- ClientPlayerEntity ----
    private val fNetworkHandler = field(clientPlayerClass, "field_3944")
    private val fInput = field(clientPlayerClass, "field_3913")

    // ---- ClientWorld ----
    private val mWorldEntities = method(worldClass, "method_18112")

    // ---- ClientPlayerInteractionManager ----
    private val mAttackEntity = if (playerClass != null && entityClass != null) {
        method(interactionClass, "method_2918", playerClass, entityClass)
    } else null
    private val mIsBreakingBlock = method(interactionClass, "method_2923")
    private val fBreakingBlock = field(interactionClass, "field_3717")

    // ---- Network ----
    private val mSendPacket = if (packetClass != null) {
        method(classOf(clientPlayerClass, "field_3944"), "method_52787", packetClass)
    } else null
    private val ctorLookPacket: Constructor<*>? = runCatching {
        lookPacketClass?.getConstructor(
            java.lang.Float.TYPE,
            java.lang.Float.TYPE,
            java.lang.Boolean.TYPE,
            java.lang.Boolean.TYPE
        )
    }.getOrNull()

    // ---- Box / Vec3d fields ----
    private val fBoxMinX = field(cls("net.minecraft.class_238"), "field_1323")
    private val fBoxMinY = field(cls("net.minecraft.class_238"), "field_1322")
    private val fBoxMinZ = field(cls("net.minecraft.class_238"), "field_1321")
    private val fBoxMaxX = field(cls("net.minecraft.class_238"), "field_1320")
    private val fBoxMaxY = field(cls("net.minecraft.class_238"), "field_1325")
    private val fBoxMaxZ = field(cls("net.minecraft.class_238"), "field_1324")
    private val fVecX = field(vec3dClass, "field_1352")
    private val fVecY = field(vec3dClass, "field_1351")
    private val fVecZ = field(vec3dClass, "field_1350")

    // ---- Items ----
    private val mStackEmpty = method(itemStackClass, "method_7960")
    private val mStackItem = method(itemStackClass, "method_7909")
    private val mItemKey = method(itemClass, "method_7876")

    // ---- Options / perspective ----
    private val mGetPerspective = method(optionsClass, "method_31044")
    private val mIsFirstPerson = method(cls("net.minecraft.class_5498"), "method_31034")

    // ---- Movement input ----
    private val fPlayerInput = field(inputClass, "field_54155")
    private val fInputForward = field(playerInputClass, "comp_3159")
    private val fInputBackward = field(playerInputClass, "comp_3160")
    private val fInputLeft = field(playerInputClass, "comp_3161")
    private val fInputRight = field(playerInputClass, "comp_3162")
    private val fMovementVector = field(inputClass, "field_55868")
    private val fVec2X = field(vec2fClass, "field_1343")
    private val fVec2Y = field(vec2fClass, "field_1342")
    private val ctorVec2f: Constructor<*>? = runCatching {
        vec2fClass?.getConstructor(java.lang.Float.TYPE, java.lang.Float.TYPE)
    }.getOrNull()

    private var profileNameMethod: Method? = null

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun classOf(clazz: Class<*>?, fieldName: String): Class<*>? {
        val holder = field(clazz, fieldName) ?: return null
        return holder.type
    }

    private fun field(clazz: Class<*>?, name: String): Field? {
        var current = clazz
        while (current != null) {
            try {
                val found = current.getDeclaredField(name)
                if (!found.isAccessible) runCatching { found.isAccessible = true }
                return found
            } catch (_: Throwable) {
            }
            current = current.superclass
        }
        return null
    }

    private fun method(clazz: Class<*>?, name: String, vararg params: Class<*>): Method? {
        if (clazz == null) return null
        try {
            val found = clazz.getMethod(name, *params)
            if (!found.isAccessible) runCatching { found.isAccessible = true }
            return found
        } catch (_: Throwable) {
            return null
        }
    }

    private fun get(target: Any?, f: Field?): Any? {
        if (target == null || f == null) return null
        return try {
            f.get(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun set(target: Any?, f: Field?, value: Any?) {
        if (target == null || f == null) return
        try {
            f.set(target, value)
        } catch (_: Throwable) {
        }
    }

    private fun call(target: Any?, m: Method?, vararg args: Any?): Any? {
        if (m == null) return null
        return try {
            // target is null for static methods (e.g. MinecraftClient.getInstance)
            m.invoke(target, *args)
        } catch (_: Throwable) {
            null
        }
    }

    private fun asDouble(value: Any?, fallback: Double = 0.0): Double =
        (value as? Number)?.toDouble() ?: fallback

    private fun asFloat(value: Any?, fallback: Float = 0f): Float =
        (value as? Number)?.toFloat() ?: fallback

    // ------------------------------------------------------------------
    // Game access
    // ------------------------------------------------------------------

    fun minecraftClient(): Any? = call(null, mMcGetInstance)

    fun player(mc: Any?): Any? = get(mc, fMcPlayer)

    fun world(mc: Any?): Any? = get(mc, fMcWorld)

    fun hasScreen(mc: Any?): Boolean = get(mc, fMcScreen) != null

    fun interactionManager(mc: Any?): Any? = get(mc, fMcInteraction)

    fun entityList(world: Any?): List<Any> {
        val iterable = call(world, mWorldEntities) as? Iterable<*> ?: return emptyList()
        val out = ArrayList<Any>()
        for (element in iterable) {
            if (element != null) out.add(element)
        }
        return out
    }

    fun isPlayerEntity(entity: Any): Boolean = playerClass?.isInstance(entity) == true

    fun isLiving(entity: Any): Boolean = livingClass?.isInstance(entity) == true

    fun isAnimal(entity: Any): Boolean = animalClass?.isInstance(entity) == true

    fun isAlive(entity: Any): Boolean = call(entity, mIsAlive) as? Boolean ?: true

    fun isDead(entity: Any): Boolean = call(entity, mIsDead) as? Boolean ?: false

    fun isSpectator(entity: Any): Boolean = call(entity, mIsSpectator) as? Boolean ?: false

    fun entityName(entity: Any): String {
        if (!isPlayerEntity(entity)) return ""
        val profile = call(entity, mGetGameProfile) ?: return ""
        val nameMethod = profileNameMethod ?: runCatching {
            profile.javaClass.getMethod("getName")
        }.getOrNull()?.also { profileNameMethod = it }
        return call(profile, nameMethod) as? String ?: ""
    }

    fun entityX(entity: Any): Double = asDouble(call(entity, mGetX))
    fun entityY(entity: Any): Double = asDouble(call(entity, mGetY))
    fun entityZ(entity: Any): Double = asDouble(call(entity, mGetZ))

    fun entityBox(entity: Any): BoxData? {
        val box = get(entity, fBoundingBox) ?: return null
        return BoxData(
            minX = asDouble(get(box, fBoxMinX)),
            minY = asDouble(get(box, fBoxMinY)),
            minZ = asDouble(get(box, fBoxMinZ)),
            maxX = asDouble(get(box, fBoxMaxX)),
            maxY = asDouble(get(box, fBoxMaxY)),
            maxZ = asDouble(get(box, fBoxMaxZ))
        )
    }

    fun eyePos(entity: Any): Vec3 {
        val eye = call(entity, mGetEyePos)
        if (eye != null) {
            return Vec3(
                asDouble(get(eye, fVecX), entityX(entity)),
                asDouble(get(eye, fVecY), entityY(entity)),
                asDouble(get(eye, fVecZ), entityZ(entity))
            )
        }
        return Vec3(
            entityX(entity),
            asDouble(call(entity, mGetEyeY), entityY(entity)),
            entityZ(entity)
        )
    }

    fun yaw(entity: Any): Float = asFloat(get(entity, fYaw))
    fun pitch(entity: Any): Float = asFloat(get(entity, fPitch))

    fun onGround(entity: Any): Boolean = get(entity, fOnGround) as? Boolean ?: false

    /**
     * Sets the client rotation. lastYaw/lastPitch are updated too so the
     * camera turns without a smoothing lag on the next frame.
     */
    fun setRotation(player: Any, yaw: Float, pitch: Float) {
        set(player, fYaw, yaw)
        set(player, fPitch, pitch)
        set(player, fLastYaw, yaw)
        set(player, fLastPitch, pitch)
    }

    fun health(entity: Any): Float = asFloat(call(entity, mGetHealth), 20f)
    fun maxHealth(entity: Any): Float = asFloat(call(entity, mGetMaxHealth), 20f)
    fun armor(entity: Any): Int = (call(entity, mGetArmor) as? Number)?.toInt() ?: 0
    fun isSprinting(entity: Any): Boolean = call(entity, mIsSprinting) as? Boolean ?: false
    fun setSprinting(entity: Any, sprinting: Boolean) {
        call(entity, mSetSprinting, sprinting)
    }

    fun heldItemKey(entity: Any): String {
        val stack = call(entity, mGetMainHandStack) ?: return ""
        if (call(stack, mStackEmpty) as? Boolean == true) return ""
        val item = call(stack, mStackItem) ?: return ""
        return call(item, mItemKey) as? String ?: ""
    }

    fun isStrafing(player: Any): Boolean {
        val input = get(player, fInput) ?: return false
        val playerInput = get(input, fPlayerInput) ?: return false
        val left = get(playerInput, fInputLeft) as? Boolean ?: false
        val right = get(playerInput, fInputRight) as? Boolean ?: false
        return left || right
    }

    fun isMoving(player: Any): Boolean {
        val input = get(player, fInput) ?: return false
        val playerInput = get(input, fPlayerInput) ?: return false
        val forward = get(playerInput, fInputForward) as? Boolean ?: false
        val backward = get(playerInput, fInputBackward) as? Boolean ?: false
        val left = get(playerInput, fInputLeft) as? Boolean ?: false
        val right = get(playerInput, fInputRight) as? Boolean ?: false
        return forward || backward || left || right
    }

    /** Scales the player's movement input for this tick (Silent Aim "Slow"). */
    fun scaleMovement(player: Any, factor: Float) {
        val input = get(player, fInput) ?: return
        val current = get(input, fMovementVector) ?: return
        val ctor = ctorVec2f ?: return
        try {
            val x = asFloat(get(current, fVec2X)) * factor
            val y = asFloat(get(current, fVec2Y)) * factor
            set(input, fMovementVector, ctor.newInstance(x, y))
        } catch (_: Throwable) {
        }
    }

    fun isBreakingBlock(mc: Any?): Boolean {
        val manager = interactionManager(mc) ?: return false
        val direct = get(manager, fBreakingBlock) as? Boolean
        if (direct != null) return direct
        return call(manager, mIsBreakingBlock) as? Boolean ?: false
    }

    fun isFirstPerson(mc: Any?): Boolean {
        val options = get(mc, fMcOptions) ?: return true
        val perspective = call(options, mGetPerspective) ?: return true
        return call(perspective, mIsFirstPerson) as? Boolean ?: true
    }

    fun attackCooldownReady(player: Any): Boolean {
        val progress = asFloat(call(player, mAttackCooldown, 0.5f), 1f)
        return progress >= 1f
    }

    fun resetAttackCooldown(player: Any) {
        call(player, mResetAttack)
    }

    fun vanillaEntityRange(player: Any): Double =
        asDouble(call(player, mInteractionRange), 3.0).let { if (it > 0.0) it else 3.0 }

    fun attackEntity(mc: Any?, target: Any) {
        val manager = interactionManager(mc) ?: return
        val player = player(mc) ?: return
        call(manager, mAttackEntity, player, target)
    }

    fun swingHand(player: Any) {
        val hand = try {
            fHandMainHand?.get(null)
        } catch (_: Throwable) {
            null
        } ?: return
        call(player, mSwingHand, hand)
    }

    /** Sends a look-only movement packet with the given rotation (Silent Aim). */
    fun sendLookPacket(player: Any, yaw: Float, pitch: Float, onGround: Boolean) {
        val handler = get(player, fNetworkHandler) ?: return
        val packet = try {
            ctorLookPacket?.newInstance(yaw, pitch, onGround, false)
        } catch (_: Throwable) {
            null
        } ?: return
        call(handler, mSendPacket, packet)
    }
}
