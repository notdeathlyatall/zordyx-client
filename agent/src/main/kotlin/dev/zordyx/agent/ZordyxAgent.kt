package dev.zordyx.agent

import java.lang.instrument.Instrumentation
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.time.LocalDateTime
import java.util.function.LongConsumer

/**
 * Entry point of the injected internal overlay. Java's [Agent]
 * calls [start] from the Minecraft JVM.
 *
 * The overlay renders directly inside Minecraft's OpenGL window through a
 * `GLFW.glfwSwapBuffers` bytecode hook (no Swing/AWT, no second OS window).
 *
 * Detach support: while attached, a small marker file is kept in the session
 * folder. The Rust launcher treats that file as "injected" and, when Detach is
 * pressed (or when Detach is clicked inside the overlay), unhooks the render
 * callback, restores the cursor mode, disposes GL resources and deletes the
 * marker, leaving Minecraft running untouched.
 */
object ZordyxAgent {
    private val lock = Any()

    @Volatile
    private var running = false

    @Volatile
    private var logFile: Path? = null

    @Volatile
    private var overlayRef: InternalOverlay? = null

    @JvmStatic
    fun start(sessionPathText: String, fabricPresent: Boolean, instrumentation: Instrumentation?) {
        synchronized(lock) {
            if (running) {
                log("Overlay is already attached; showing it again")
                overlayRef?.isOpen = true
                return
            }

            try {
                val sessionPath = Paths.get(sessionPathText)
                val session = SessionStore.load(sessionPath)
                logFile = session.logPath
                log(
                    "Starting internal overlay for ${session.username} " +
                        "(target: Minecraft ${session.minecraftVersion} ${session.loader})"
                )

                if (!fabricPresent) {
                    // Third-party clients can hide or replace Fabric's classes.
                    // The overlay only needs GLFW, so continue with a warning.
                    log(
                        "Fabric Loader was not detected in this Minecraft process; " +
                            "continuing because the overlay only needs GLFW."
                    )
                }

                if (instrumentation == null) {
                    throw IllegalStateException("Instrumentation handle is unavailable; cannot hook GLFW.glfwSwapBuffers.")
                }

                // Drop any stale detach request from an earlier session.
                session.detachRequestPath?.let { path ->
                    try {
                        Files.deleteIfExists(path)
                    } catch (_: Throwable) {
                    }
                }

                val config = ConfigStore.load(session.configPath)

                // Find GLFW's classloader and install the swapBuffers hook first.
                var overlayHolder: InternalOverlay? = null
                var combatHolder: CombatRuntime? = null
                val callback = LongConsumer { window ->
                    val current = overlayHolder ?: return@LongConsumer
                    try {
                        current.onFrame(window) {
                            val flag = session.detachRequestPath
                            flag != null && Files.exists(flag)
                        }
                        val combat = combatHolder
                        if (combat != null && running) {
                            combat.tick(current.isOpen)
                            if (!current.isOpen) {
                                current.drawAimIndicator(window, combat.indicatorActive)
                            }
                        }
                    } catch (error: Throwable) {
                        log("Overlay frame error: ${error.stackTraceToString()}")
                        current.closeAndRestoreCursor(window, forceVisible = true)
                        current.dispose()
                        detach("render error", session)
                    }
                }

                val glfwLoader = SwapHook.install(instrumentation, callback)
                val gl = GlBridge(glfwLoader)

                // Combat modules: reflection bridge plus doAttack / Input.tick hooks.
                val combatBridge = McBridge(glfwLoader)
                val combat = CombatRuntime(combatBridge, config)
                combatHolder = combat
                if (combatBridge.available) {
                    CombatHooks.installAttack(instrumentation, glfwLoader, combat.attackHandler())
                    CombatHooks.installInput(instrumentation, glfwLoader, combat.inputTickHandler())
                } else {
                    log("Combat modules unavailable: Minecraft classes not found (intermediary runtime expected)")
                }

                val overlay = InternalOverlay(gl, session, config) {
                    detach("requested from overlay or Zordyx Client", session)
                }
                overlayHolder = overlay
                overlayRef = overlay
                running = true
                writeMarker(session)

                log("Internal overlay ready (keybind: ${config.keybind})")
            } catch (error: Throwable) {
                running = false
                SwapHook.clearCallback()
                CombatHooks.clearCallbacks()
                log("Agent start failed: ${error.stackTraceToString()}")
                throw error
            }
        }
    }

    private fun writeMarker(session: Session) {
        val path = session.attachMarkerPath ?: return
        try {
            path.parent?.let { Files.createDirectories(it) }
            val text = "{\n" +
                "  \"pid\": ${ProcessHandle.current().pid()},\n" +
                "  \"minecraftVersion\": \"${session.minecraftVersion}\",\n" +
                "  \"loader\": \"${session.loader}\",\n" +
                "  \"attachedAt\": \"${LocalDateTime.now()}\"\n" +
                "}\n"
            Files.writeString(
                path,
                text,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            )
        } catch (error: Throwable) {
            log("Could not write attach marker: ${error.message}")
        }
    }

    /**
     * Unhook and remove the overlay without touching the game.
     */
    private fun detach(reason: String, session: Session) {
        synchronized(lock) {
            if (!running && overlayRef == null) return
            running = false
            overlayRef = null
            SwapHook.clearCallback()
            CombatHooks.clearCallbacks()
            log("Detaching internal overlay ($reason)")

            try {
                session.attachMarkerPath?.let { Files.deleteIfExists(it) }
            } catch (_: Throwable) {
            }
            try {
                session.detachRequestPath?.let { Files.deleteIfExists(it) }
            } catch (_: Throwable) {
            }

            log("Internal overlay detached; Minecraft keeps running")
        }
    }

    fun log(message: String) {
        val path = logFile ?: return
        try {
            path.parent?.let { Files.createDirectories(it) }
            val line = "[${LocalDateTime.now()}] $message\n"
            Files.writeString(
                path,
                line,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
            )
        } catch (_: Throwable) {
            // Logging must never break the game.
        }
    }
}
