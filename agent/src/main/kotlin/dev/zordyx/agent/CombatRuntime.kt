package dev.zordyx.agent

import java.util.function.Function

/**
 * Runtime logic for the two working combat modules:
 *
 * - **Aim Assist**: turns the player's real rotation toward the best target
 *   inside the configured distance, max angle, item and block-break rules.
 *   Modes: Simple (constant turn rate), Adaptive (proportional step) and
 *   Blatant (instant snap).
 * - **Silent Aim**: keeps the camera still and, on attack, spoofs the look
 *   rotation in a look packet and attacks the best target directly.
 *   "Use Reach" takes the range from the Reach module, "Use Hitboxes" grows
 *   the target box with the Hitboxes module settings, "Movement" changes the
 *   way the player moves while locked (Proper = no sprint, Slow = 60% speed,
 *   None = untouched) and "3rd Person Aim View" turns the visible model toward
 *   the target while in third person. "Aim Indicator" shows a small marker at
 *   the crosshair while a target is locked.
 *
 * Called on Minecraft's render thread only (frame callback, doAttack and
 * Input.tick run on that thread).
 */
class CombatRuntime(private val bridge: McBridge, private val config: Config) {
    private val aimModule: Module? = ModuleCatalog.module("combat", "aimassist")
    private val silentModule: Module? = ModuleCatalog.module("combat", "silentaim")
    private val reachModule: Module? = ModuleCatalog.module("combat", "reach")
    private val hitboxModule: Module? = ModuleCatalog.module("combat", "hitboxes")

    /** True while Silent Aim has a target and "Aim Indicator" is enabled. */
    @Volatile
    var indicatorActive: Boolean = false
        private set

    /** True while Silent Aim has a locked target (used by the input hook). */
    @Volatile
    private var silentLocked: Boolean = false

    private var lastFrameNanos = 0L
    private var lastErrorLogNanos = 0L

    // ------------------------------------------------------------------
    // Setting helpers
    // ------------------------------------------------------------------

    private fun toggle(module: Module?, id: String): Setting.Toggle? =
        module?.settings?.firstOrNull { it.id == id } as? Setting.Toggle

    private fun slider(module: Module?, id: String): Setting.Slider? =
        module?.settings?.firstOrNull { it.id == id } as? Setting.Slider

    private fun dropdown(module: Module?, id: String): Setting.Dropdown? =
        module?.settings?.firstOrNull { it.id == id } as? Setting.Dropdown

    private fun bool(module: Module?, id: String): Boolean {
        val setting = toggle(module, id) ?: return false
        return config.bool(module!!, setting)
    }

    private fun number(module: Module?, id: String, fallback: Float): Float {
        val setting = slider(module, id) ?: return fallback
        return config.number(module!!, setting)
    }

    private fun option(module: Module?, id: String, fallback: String): String {
        val setting = dropdown(module, id) ?: return fallback
        return setting.options[config.optionIndex(module!!, setting).coerceIn(setting.options.indices)]
    }

    // ------------------------------------------------------------------
    // Frame tick (render thread)
    // ------------------------------------------------------------------

    fun tick(overlayOpen: Boolean) {
        try {
            tickInternal(overlayOpen)
        } catch (error: Throwable) {
            logError("Combat tick", error)
        }
    }

    private fun tickInternal(overlayOpen: Boolean) {
        val now = System.nanoTime()
        val dt = if (lastFrameNanos == 0L) {
            0.016f
        } else {
            ((now - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.1f)
        }
        lastFrameNanos = now
        indicatorActive = false
        if (!bridge.available) return
        val mc = bridge.minecraftClient() ?: return
        val player = bridge.player(mc) ?: return
        if (overlayOpen || bridge.hasScreen(mc)) {
            silentLocked = false
            return
        }
        val aimEnabled = aimModule != null && config.isEnabled(aimModule)
        val silentEnabled = silentModule != null && config.isEnabled(silentModule)
        if (!aimEnabled && !silentEnabled) {
            silentLocked = false
            return
        }
        val world = bridge.world(mc) ?: return
        val eye = bridge.eyePos(player)
        val entities = bridge.entityList(world)
        if (aimEnabled) runAimAssist(mc, player, entities, eye, dt)
        silentLocked = if (silentEnabled) runSilentAim(mc, player, entities, eye) else false
    }

    // ------------------------------------------------------------------
    // Aim Assist
    // ------------------------------------------------------------------

    private fun runAimAssist(mc: Any, player: Any, entities: List<Any>, eye: Vec3, dt: Float) {
        val module = aimModule ?: return
        if (bridge.isSpectator(player)) return

        // Limit to Items: only run while holding a matching item.
        val held = bridge.heldItemKey(player)
        val itemOption = option(module, "limitToItems", "Disabled")
        if (!AimMath.itemAllowed(itemOption, held)) return

        // Check Block Break: pause while mining unless the whitelist tool is held.
        if (bool(module, "checkBlockBreak") && bridge.isBreakingBlock(mc)) {
            if (!AimMath.toolAllowed(option(module, "breakWhitelist", "None"), held)) return
        }

        // Require Mouse Down: only run while the left button is held.
        if (bool(module, "requireMouseDown") && (!focused() || !InputHooks.leftDown())) return

        val mode = option(module, "mode", "Simple")
        val (allowPlayers, allowMobs, allowAnimals) =
            AimMath.targetFlags(option(module, "targetSettings", "Players, Mobs, Animals"))
        val yaw = bridge.yaw(player)
        val pitch = bridge.pitch(player)
        val candidates = buildTargets(
            player, entities, eye, yaw, pitch,
            allowPlayers, allowMobs, allowAnimals
        )
        val distance = number(module, "distance", 4.5f)
        val maxAngle = number(module, "maxAngle", 90f)
        val filtered = candidates.filter { it.distance <= distance && it.angle <= maxAngle }
        val best = AimMath.pickTarget(filtered, option(module, "targetMode", "Distance")) ?: return

        val closestArea = option(module, "targetArea", "Center") == "Closest"
        val point = AimMath.aimPoint(eye, best, closestArea)
        val (targetYaw, targetPitch) = AimMath.lookAngles(eye, point)
        val horizontalSpeed = number(module, "horizontalSpeed", 1.0f).coerceAtLeast(0.1f)
        val verticalSpeed = number(module, "verticalSpeed", 1.0f).coerceAtLeast(0.1f)
        val aimVertically = bool(module, "aimVertically")
        val strafeBoost = bool(module, "strafeIncrease") && bridge.isStrafing(player)
        val (newYaw, newPitch) = AimMath.stepRotation(
            yaw, pitch, targetYaw, targetPitch, mode,
            horizontalSpeed, verticalSpeed, aimVertically, strafeBoost, dt
        )
        bridge.setRotation(player, newYaw, newPitch)
    }

    // ------------------------------------------------------------------
    // Silent Aim
    // ------------------------------------------------------------------

    private fun runSilentAim(mc: Any, player: Any, entities: List<Any>, eye: Vec3): Boolean {
        val module = silentModule ?: return false
        if (bridge.isSpectator(player)) return false
        val target = findSilentTarget(mc, player, entities, eye) ?: return false

        // 3rd Person Aim View: turn the visible model/camera toward the target.
        if (bool(module, "thirdPerson") && !bridge.isFirstPerson(mc)) {
            val point = AimMath.aimPoint(eye, target, false)
            val (targetYaw, targetPitch) = AimMath.lookAngles(eye, point)
            bridge.setRotation(player, targetYaw, targetPitch)
        }
        if (bool(module, "aimIndicator")) indicatorActive = true
        return true
    }

    private fun findSilentTarget(mc: Any, player: Any, entities: List<Any>, eye: Vec3): AimTargetInfo? {
        val module = silentModule ?: return null
        val radius = if (bool(module, "reach")) {
            number(reachModule, "range", 3.5f).toDouble().coerceAtLeast(3.0)
        } else {
            bridge.vanillaEntityRange(player)
        }
        val useHitboxes = bool(module, "hitboxes")
        val hitboxSize = if (useHitboxes) number(hitboxModule, "size", 0.4f).toDouble().coerceAtLeast(0.05) else 0.0
        val hitboxPlayers = useHitboxes && bool(hitboxModule, "players")
        val hitboxMobs = useHitboxes && bool(hitboxModule, "mobs")
        val yaw = bridge.yaw(player)
        val pitch = bridge.pitch(player)
        val candidates = buildTargets(
            player, entities, eye, yaw, pitch,
            includePlayers = true, includeMobs = true, includeAnimals = true,
            boxExpand = hitboxSize, expandPlayers = hitboxPlayers, expandMobs = hitboxMobs
        )
        val inRange = candidates.filter { it.distance <= radius }
        return AimMath.pickTarget(inRange, "Distance")
    }

    /**
     * Handler for the `MinecraftClient.doAttack()` hook. Returns true when the
     * attack was already sent with the spoofed rotation, so the vanilla attack
     * is skipped.
     */
    fun attackHandler(): Function<Any?, Any?> = Function { mc ->
        try {
            handleAttack(mc)
        } catch (error: Throwable) {
            logError("Silent Aim attack", error)
            false
        }
    }

    private fun handleAttack(mc: Any?): Boolean {
        if (!bridge.available || mc == null) return false
        val module = silentModule ?: return false
        if (!config.isEnabled(module)) return false
        if (bridge.hasScreen(mc)) return false
        val player = bridge.player(mc) ?: return false
        val world = bridge.world(mc) ?: return false
        if (bridge.isSpectator(player)) return false
        // Keep the normal attack cooldown: let vanilla handle clicks before it is ready.
        if (!bridge.attackCooldownReady(player)) return false
        val eye = bridge.eyePos(player)
        val target = findSilentTarget(mc, player, bridge.entityList(world), eye) ?: return false

        val realYaw = bridge.yaw(player)
        val realPitch = bridge.pitch(player)
        val point = AimMath.aimPoint(eye, target, false)
        val (spoofYaw, spoofPitch) = AimMath.lookAngles(eye, point)

        // Turn the client for the local swing, send the spoofed look packet,
        // attack the entity directly, then put the camera rotation back.
        bridge.setRotation(player, spoofYaw, spoofPitch)
        bridge.sendLookPacket(player, spoofYaw, spoofPitch, bridge.onGround(player))
        bridge.attackEntity(mc, target.handle)
        bridge.swingHand(player)
        bridge.resetAttackCooldown(player)
        bridge.setRotation(player, realYaw, realPitch)
        return true
    }

    /** Handler for the `Input.tick()` return hook (Silent Aim movement). */
    fun inputTickHandler(): Runnable = Runnable {
        try {
            inputTick()
        } catch (error: Throwable) {
            logError("Silent Aim movement", error)
        }
    }

    private fun inputTick() {
        if (!silentLocked) return
        val module = silentModule ?: return
        if (!config.isEnabled(module)) return
        val mc = bridge.minecraftClient() ?: return
        val player = bridge.player(mc) ?: return
        when (option(module, "movement", "Proper")) {
            "Slow" -> bridge.scaleMovement(player, 0.6f)
            "Proper" -> if (bridge.isSprinting(player)) bridge.setSprinting(player, false)
            else -> {} // "None"
        }
    }

    // ------------------------------------------------------------------
    // Target collection
    // ------------------------------------------------------------------

    private fun buildTargets(
        player: Any,
        entities: List<Any>,
        eye: Vec3,
        yaw: Float,
        pitch: Float,
        includePlayers: Boolean,
        includeMobs: Boolean,
        includeAnimals: Boolean,
        boxExpand: Double = 0.0,
        expandPlayers: Boolean = false,
        expandMobs: Boolean = false
    ): List<AimTargetInfo> {
        val out = ArrayList<AimTargetInfo>()
        for (entity in entities) {
            if (entity === player) continue
            if (!bridge.isLiving(entity)) continue
            if (!bridge.isAlive(entity) || bridge.isDead(entity)) continue
            if (bridge.isSpectator(entity)) continue
            val isPlayer = bridge.isPlayerEntity(entity)
            val isAnimal = bridge.isAnimal(entity)
            val typeAllowed = when {
                isPlayer -> includePlayers
                isAnimal -> includeAnimals
                else -> includeMobs
            }
            if (!typeAllowed) continue
            val name = if (isPlayer) bridge.entityName(entity) else ""
            if (isPlayer && name.isNotEmpty() &&
                config.friends.any { it.equals(name, ignoreCase = true) }
            ) continue
            val raw = bridge.entityBox(entity) ?: continue
            val expand = if (boxExpand > 0.0 && ((isPlayer && expandPlayers) || (!isPlayer && expandMobs))) {
                boxExpand
            } else {
                0.0
            }
            val base = AimTargetInfo(
                handle = entity,
                name = name,
                isPlayer = isPlayer,
                minX = raw.minX - expand,
                minY = raw.minY - expand,
                minZ = raw.minZ - expand,
                maxX = raw.maxX + expand,
                maxY = raw.maxY + expand,
                maxZ = raw.maxZ + expand,
                distance = 0.0,
                armor = bridge.armor(entity),
                health = bridge.health(entity),
                maxHealth = bridge.maxHealth(entity),
                holdingWeapon = AimMath.isWeaponKey(bridge.heldItemKey(entity)),
                yawDelta = 0f,
                pitchDelta = 0f,
                angle = 0f
            )
            val distance = AimMath.distanceToBox(eye, base)
            val centre = AimMath.aimPoint(eye, base, false)
            val (targetYaw, targetPitch) = AimMath.lookAngles(eye, centre)
            out.add(
                base.copy(
                    distance = distance,
                    yawDelta = AimMath.deltaYaw(yaw, targetYaw),
                    pitchDelta = AimMath.deltaPitch(pitch, targetPitch),
                    angle = AimMath.angleBetween(yaw, pitch, targetYaw, targetPitch)
                )
            )
        }
        return out
    }

    private fun focused(): Boolean =
        Keyboard.foregroundProcessId() == ProcessHandle.current().pid().toInt()

    private fun logError(context: String, error: Throwable) {
        val now = System.nanoTime()
        if (now - lastErrorLogNanos < 10_000_000_000L) return
        lastErrorLogNanos = now
        ZordyxAgent.log("$context error: ${error.javaClass.simpleName}: ${error.message}")
    }
}
