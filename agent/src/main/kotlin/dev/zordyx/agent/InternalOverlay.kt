package dev.zordyx.agent

import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Internal OpenGL overlay drawn directly inside Minecraft's window on the
 * game's Render thread via [SwapHook].
 *
 * The whole glass UI is painted by Java2D into one ARGB image ([UiRenderer]),
 * uploaded as one RGBA texture and drawn as one textured quad. Right Alt
 * (configurable in config.json) opens and closes it.
 */
class InternalOverlay(
    private val gl: GlBridge,
    private val session: Session,
    private val config: Config,
    private val onDetachRequested: () -> Unit
) {
    @Volatile
    var isOpen: Boolean = false

    private var initialized = false
    private var disposed = false

    // GL resources
    private var program = 0
    private var vao = 0
    private var vbo = 0
    private var uiTex = 0
    private var whiteTex = 0

    // Uniform locations
    private var uResolution = -1
    private var uTint = -1
    private var uTex = -1

    // UI texture cache state
    private var uiDirty = true
    private var revision = 0L
    private var lastRevision = -1L
    private var lastRenderScale = -1f
    private var lastHoverNav: String? = null
    private var lastHoverModule: String? = null
    private var lastHoverSetting: String? = null
    private var lastHoverDetach = false
    private var lastActiveSetting: String? = null
    private var lastModuleScroll = 0f
    private var lastDetailScroll = 0f
    private var lastScrollbarActive = false
    private var lastCapturingKeybind = false
    private var lastHoverFriend = -1
    private var lastFriendInput: String? = null
    private var lastSearchQuery = ""
    private var lastSearchFocused = false
    private var lastNotice: String? = null
    private var hasRendered = false

    private val skin: BufferedImage? = run {
        try {
            val path = session.skinPath
            if (path != null && Files.isRegularFile(path)) ImageIO.read(path.toFile()) else null
        } catch (_: Throwable) {
            null
        }
    }

    // Reusable 6-vertex quad buffer: (x, y, u, v)
    private val quadBuf: FloatBuffer = ByteBuffer
        .allocateDirect(6 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    // Window / interaction state
    private var savedCursorMode: Int? = null
    private var cursorWasOverridden = false
    private var panelX = -1f
    private var panelY = -1f
    private var wasMouseDown = false
    private var wasRightDown = false
    private var draggingWindow = false
    private var draggingModuleScroll = false
    private var scrollGrabOffset = 0f
    private var draggingDetailScroll = false
    private var detailScrollGrabOffset = 0f
    private var activeSlider: Setting.Slider? = null
    private var activeSliderModule: Module? = null
    private var grabDx = 0f
    private var grabDy = 0f

    // Hover state in logical coordinates
    private var hoverNav: String? = null
    private var hoverModule: String? = null
    private var hoverSetting: String? = null
    private var hoverDetach = false
    private var hoverScrollbar = false
    private var hoverDetailScrollbar = false
    private var hoverFriend = -1
    private var moduleScroll = 0f
    private var moduleScrollTarget = 0f
    private var detailScroll = 0f
    private var capturingKeybind = false
    /** Non-null while the Friends page is waiting for a name to be typed. */
    private var friendInput: String? = null
    /** Text typed into the module search bar and whether it has keyboard focus. */
    private var searchQuery = ""
    private var searchFocused = false
    /** Transient toast text and its expiry timestamp. */
    private var notice: String? = null
    private var noticeUntilNanos = 0L

    // Open animation (0..1) and frame timing.
    private var openProgress = 1f
    private var lastAnimationTick = 0L

    private val settingsModule: Module? = ModuleCatalog.module("general", "settings")
    private val animationsToggle: Setting.Toggle? =
        (settingsModule?.settings?.firstOrNull { it.id == "animations" }) as? Setting.Toggle

    // Key polling (render thread only). Every virtual key is tracked so keybind
    // capture accepts any key and the Friends name field can read typing.
    private val keyStates = BooleanArray(256)
    private var detachCheckTick = 0

    // Saved GL state scratch
    private val savedViewport = IntArray(4)

    init {
        for (vk in 1..254) {
            keyStates[vk] = Keyboard.isDown(vk)
        }
    }

    private fun animationsEnabled(): Boolean {
        val module = settingsModule ?: return true
        val toggle = animationsToggle ?: return true
        return config.bool(module, toggle)
    }

    private fun keybindCode(): Int = Keyboard.codeFor(config.keybind)

    /** Called on Minecraft's Render thread inside `GLFW.glfwSwapBuffers`. */
    fun onFrame(window: Long, detachFlagExists: () -> Boolean) {
        if (disposed) return

        val now = System.nanoTime()
        val dt = if (lastAnimationTick == 0L) 0f
        else ((now - lastAnimationTick) / 1_000_000_000f).coerceIn(0f, 0.1f)
        lastAnimationTick = now

        if (notice != null && now >= noticeUntilNanos) {
            notice = null
            uiDirty = true
        }

        // Check launcher detach flag periodically.
        detachCheckTick++
        if (detachCheckTick >= 15) {
            detachCheckTick = 0
            if (detachFlagExists()) {
                closeAndRestoreCursor(window, forceVisible = true)
                dispose()
                onDetachRequested()
                return
            }
        }

        val focused = isFocused(window)
        val keybindCode = keybindCode()
        val pressedCodes = ArrayList<Int>(4)

        // Poll physical keys directly on the render thread (fast Win32 call).
        // Mouse buttons (VK 1..6) are handled separately as clicks/drags.
        for (vk in 7..254) {
            val down = Keyboard.isDown(vk)
            if (down && !keyStates[vk]) pressedCodes.add(vk)
            keyStates[vk] = down
        }

        val wasOpen = isOpen
        if (!isOpen) {
            if (focused && pressedCodes.contains(keybindCode)) {
                isOpen = true
                capturingKeybind = false
                friendInput = null
                searchQuery = ""
                searchFocused = false
                hoverFriend = -1
                notice = null
                draggingWindow = false
                draggingModuleScroll = false
                draggingDetailScroll = false
                detailScroll = 0f
                activeSlider = null
                activeSliderModule = null
                openProgress = if (animationsEnabled()) 0f else 1f
                uiDirty = true
                InputHooks.install(gl.getWin32Window(window))
            } else {
                restoreCursorIfNeeded(window)
                InputHooks.uninstall()
                wasMouseDown = false
                wasRightDown = false
                return
            }
        } else if (!InputHooks.isInstalled) {
            InputHooks.install(gl.getWin32Window(window))
        }

        // Unlock cursor while overlay is open so the user can click controls.
        if (!cursorWasOverridden) {
            savedCursorMode = gl.getCursorMode(window)
            if (savedCursorMode != GlBridge.GLFW_CURSOR_NORMAL) {
                gl.setCursorMode(window, GlBridge.GLFW_CURSOR_NORMAL)
                cursorWasOverridden = true
            }
        }

        val (winW, winH) = gl.getWindowSize(window)
        val (fbW, fbH) = gl.getFramebufferSize(window)
        if (winW <= 0 || winH <= 0 || fbW <= 0 || fbH <= 0) return

        // Fit the overlay comfortably inside the Minecraft window.
        val fitScale = min(winW * 0.92f / UiLayout.WIDTH, winH * 0.92f / UiLayout.HEIGHT)
            .coerceIn(0.45f, 1.35f)

        if (panelX < 0f || panelY < 0f) {
            val savedX = config.overlayX?.toFloat()
            val savedY = config.overlayY?.toFloat()
            panelX = savedX ?: ((winW - UiLayout.WIDTH * fitScale) * 0.5f)
            panelY = savedY ?: ((winH - UiLayout.HEIGHT * fitScale) * 0.5f)
        }
        panelX = panelX.coerceIn(-UiLayout.WIDTH * fitScale * 0.6f, winW - UiLayout.WIDTH * fitScale * 0.4f)
        panelY = panelY.coerceIn(0f, winH - 60f)

        // Keybind capture (click the keybind option, then press a key), text
        // entry (Friends name / search box) and the keybind that closes the overlay.
        if (focused) {
            if (capturingKeybind) {
                val vk = pressedCodes.firstOrNull()
                if (vk != null) {
                    if (vk == 0x1B) {
                        capturingKeybind = false
                        uiDirty = true
                    } else {
                        config.keybind = keyNameForCode(vk)
                        keyStates[vk] = true
                        capturingKeybind = false
                        markChanged(save = true)
                    }
                }
            } else {
                val consumed = when {
                    friendInput != null -> handleFriendTyping(pressedCodes)
                    searchFocused -> handleSearchTyping(pressedCodes)
                    else -> emptySet()
                }
                if (wasOpen && pressedCodes.contains(keybindCode) && keybindCode !in consumed) {
                    // Only an already-open overlay closes on its keybind; the press
                    // that opened it must not immediately close it in the same frame.
                    closeAndRestoreCursor(window, forceVisible = false)
                    wasMouseDown = false
                    wasRightDown = false
                    return
                }
            }
        }

        val animating = animationsEnabled()
        if (!animating) {
            openProgress = 1f
        } else if (openProgress < 1f) {
            openProgress = (openProgress + dt / 0.22f).coerceIn(0f, 1f)
        }

        // Map the cursor into logical (980 x 620) coordinates. While the
        // overlay is open the game window procedure is subclassed: the physical
        // cursor still moves normally, while Minecraft never receives the
        // movement, clicks, wheel or key presses.
        val hooked = InputHooks.isInstalled
        val cursorPos = if (hooked) InputHooks.cursorClientPos(winW, winH) else null
        val mx: Double
        val my: Double
        if (cursorPos != null) {
            mx = cursorPos.first
            my = cursorPos.second
        } else {
            val pos = gl.getCursorPos(window)
            mx = pos.first
            my = pos.second
        }
        val mouseDown = focused && (if (hooked) InputHooks.leftDown() else gl.isMouseDown(window, 0))
        val rightDown = focused && (if (hooked) InputHooks.rightDown() else gl.isMouseDown(window, 1))
        val lx = (mx.toFloat() - panelX) / fitScale
        val ly = (my.toFloat() - panelY) / fitScale

        val section = selectedSection()
        val module = selectedModule(section)
        val visibleModules = if (searchQuery.isNotBlank()) {
            ModuleCatalog.searchModules(searchQuery)
        } else {
            section.modules
        }
        val maxScroll = UiLayout.moduleMaxScroll(visibleModules.size)
        moduleScrollTarget = moduleScrollTarget.coerceIn(0f, maxScroll)
        moduleScroll = moduleScroll.coerceIn(0f, maxScroll)
        if (animating) {
            val diff = moduleScrollTarget - moduleScroll
            if (abs(diff) > 0.05f) {
                val factor = 1f - exp((-18f * dt).toDouble()).toFloat()
                moduleScroll += diff * factor
            } else {
                moduleScroll = moduleScrollTarget
            }
        } else {
            moduleScroll = moduleScrollTarget
        }

        // Mouse wheel scrolls the module list or the settings list.
        val wheel = if (focused && hooked) InputHooks.drainWheel() else 0
        val detailMaxScroll = UiLayout.detailMaxScroll(module)
        detailScroll = detailScroll.coerceIn(0f, detailMaxScroll)
        if (wheel != 0 && UiLayout.middle.contains(lx, ly)) {
            val step = (wheel / 120f) * 72f
            moduleScrollTarget = (moduleScrollTarget - step).coerceIn(0f, maxScroll)
            if (!animating) moduleScroll = moduleScrollTarget
        } else if (wheel != 0 && UiLayout.detail.contains(lx, ly)) {
            val step = (wheel / 120f) * 72f
            detailScroll = (detailScroll - step).coerceIn(0f, detailMaxScroll)
            uiDirty = true
        }

        val navIndex = navIndexAt(lx, ly)
        val moduleIndex = moduleIndexAt(visibleModules, lx, ly, moduleScroll)
        val row = settingRowAt(module, lx, ly, detailScroll)
        val overDetail = UiLayout.detail.contains(lx, ly)
        val scrollThumb = UiLayout.moduleScrollThumb(visibleModules.size, moduleScroll)
        val scrollTrack = UiLayout.moduleScrollTrack()
        val overScrollbar = scrollThumb != null && scrollTrack.contains(lx, ly)
        val detailThumb = UiLayout.detailScrollThumb(module, detailScroll)
        val detailTrack = UiLayout.detailScrollTrack()
        val overDetailScrollbar = detailThumb != null && detailTrack.contains(lx, ly)

        // Friend rows on General -> Friends (below the Add Friend button).
        var newHoverFriend = -1
        var friendRemoveHit = false
        if (overDetail && section.id == "general" && module.id == "friends") {
            val friendTop = UiLayout.friendListTop(module)
            val firstRow = if (friendInput != null) 1 else 0
            val maxRows = ((588f - friendTop) / 34f).toInt().coerceAtLeast(1)
            for (i in config.friends.indices) {
                val rowIndex = firstRow + i
                if (rowIndex >= maxRows) break
                val rect = UiLayout.friendRow(rowIndex, friendTop)
                if (rect.contains(lx, ly)) {
                    newHoverFriend = i
                    friendRemoveHit = UiLayout.friendRemoveRect(rect).contains(lx, ly)
                    break
                }
            }
        }

        // Update hover highlight state.
        val newHoverNav = navIndex?.let { ModuleCatalog.navItem(it)?.key }
        val newHoverModule = moduleIndex?.let { visibleModules[it].id }
        val newHoverSetting = if (overDetail) row?.setting?.id else null
        val newHoverDetach = UiLayout.detach.contains(lx, ly)
        if (newHoverNav != hoverNav || newHoverModule != hoverModule ||
            newHoverSetting != hoverSetting || newHoverDetach != hoverDetach ||
            overScrollbar != hoverScrollbar || overDetailScrollbar != hoverDetailScrollbar ||
            newHoverFriend != hoverFriend
        ) {
            hoverNav = newHoverNav
            hoverModule = newHoverModule
            hoverSetting = newHoverSetting
            hoverDetach = newHoverDetach
            hoverScrollbar = overScrollbar
            hoverDetailScrollbar = overDetailScrollbar
            hoverFriend = newHoverFriend
            uiDirty = true
        }

        // Right click on a module enables or disables it.
        if (rightDown && !wasRightDown) {
            if (capturingKeybind) {
                capturingKeybind = false
                uiDirty = true
            }
            if (moduleIndex != null) {
                val target = visibleModules[moduleIndex]
                config.toggleEnabled(target)
                markChanged(save = true)
            }
        }
        wasRightDown = rightDown

        // Left mouse interaction.
        if (mouseDown && !wasMouseDown) {
            if (capturingKeybind) {
                capturingKeybind = false
                uiDirty = true
            }
            val clickedSearch = UiLayout.search.contains(lx, ly)
            if (!clickedSearch && searchFocused) {
                searchFocused = false
                uiDirty = true
            }
            when {
                newHoverDetach -> {
                    wasMouseDown = true
                    wasRightDown = rightDown
                    closeAndRestoreCursor(window, forceVisible = true)
                    dispose()
                    onDetachRequested()
                    return
                }
                clickedSearch -> {
                    friendInput = null
                    hoverFriend = -1
                    capturingKeybind = false
                    if (searchQuery.isNotEmpty() && UiLayout.searchClearRect().contains(lx, ly)) {
                        searchQuery = ""
                        moduleScroll = 0f
                        moduleScrollTarget = 0f
                    }
                    searchFocused = true
                    uiDirty = true
                }
                navIndex != null -> {
                    friendInput = null
                    hoverFriend = -1
                    clearSearchState(resetScroll = true)
                    selectNav(navIndex)
                }
                overScrollbar && scrollThumb != null -> {
                    draggingModuleScroll = true
                    if (scrollThumb.contains(lx, ly)) {
                        scrollGrabOffset = ly - scrollThumb.y
                    } else {
                        val thumbTop = (ly - scrollThumb.h / 2f)
                            .coerceIn(TRACK_TOP, TRACK_TOP + TRACK_HEIGHT - scrollThumb.h)
                        val fraction = (thumbTop - TRACK_TOP) / (TRACK_HEIGHT - scrollThumb.h)
                        moduleScroll = fraction * maxScroll
                        moduleScrollTarget = moduleScroll
                        scrollGrabOffset = scrollThumb.h / 2f
                    }
                    uiDirty = true
                }
                overDetailScrollbar && detailThumb != null -> {
                    draggingDetailScroll = true
                    if (detailThumb.contains(lx, ly)) {
                        detailScrollGrabOffset = ly - detailThumb.y
                    } else {
                        val thumbTop = (ly - detailThumb.h / 2f)
                            .coerceIn(detailTrack.y, detailTrack.bottom - detailThumb.h)
                        val travel = detailTrack.h - detailThumb.h
                        val fraction = if (travel > 0f) (thumbTop - detailTrack.y) / travel else 0f
                        detailScroll = fraction * detailMaxScroll
                        detailScrollGrabOffset = detailThumb.h / 2f
                    }
                    uiDirty = true
                }
                moduleIndex != null -> {
                    friendInput = null
                    hoverFriend = -1
                    val target = visibleModules[moduleIndex]
                    val wasSearching = searchQuery.isNotBlank()
                    clearSearchState(resetScroll = wasSearching)
                    val sectionChanged = config.section != target.sectionId
                    if (sectionChanged || config.module != target.id) {
                        if (sectionChanged) {
                            config.section = target.sectionId
                            moduleScroll = 0f
                            moduleScrollTarget = 0f
                        }
                        detailScroll = 0f
                        config.module = target.id
                        uiDirty = true
                        markChanged(save = true)
                    }
                }
                overDetail && row != null -> handleSettingPress(module, row, lx, ly)
                overDetail && newHoverFriend >= 0 -> {
                    if (friendRemoveHit) removeFriendAt(newHoverFriend)
                }
                UiLayout.shell.contains(lx, ly) -> {
                    draggingWindow = true
                    grabDx = mx.toFloat() - panelX
                    grabDy = my.toFloat() - panelY
                }
            }
        } else if (mouseDown && wasMouseDown) {
            val slider = activeSlider
            val sliderModule = activeSliderModule
            if (draggingDetailScroll) {
                val thumb = UiLayout.detailScrollThumb(module, detailScroll)
                val thumbHeight = thumb?.h ?: 30f
                val top = detailTrack.y
                val limit = (detailTrack.bottom - thumbHeight).coerceAtLeast(top)
                val thumbTop = (ly - detailScrollGrabOffset).coerceIn(top, limit)
                val travel = limit - top
                val fraction = if (travel > 0f) (thumbTop - top) / travel else 0f
                detailScroll = fraction * UiLayout.detailMaxScroll(module)
                uiDirty = true
            } else if (slider != null && sliderModule != null) {
                val sliderRow = UiLayout.settingsRows(
                    sliderModule,
                    if (sliderModule === module) detailScroll else 0f
                ).firstOrNull { it.setting === slider }
                if (sliderRow != null) {
                    config.setNumber(sliderModule, slider, UiLayout.sliderValueAt(sliderRow, slider, lx))
                    revision++
                    uiDirty = true
                }
            } else if (draggingModuleScroll) {
                val count = visibleModules.size
                val thumb = UiLayout.moduleScrollThumb(count, moduleScroll)
                val thumbHeight = thumb?.h ?: 30f
                val top = TRACK_TOP
                val limit = TRACK_TOP + TRACK_HEIGHT - thumbHeight
                val thumbTop = (ly - scrollGrabOffset).coerceIn(top, limit.coerceAtLeast(top))
                val fraction = if (limit > top) (thumbTop - top) / (limit - top) else 0f
                moduleScroll = fraction * UiLayout.moduleMaxScroll(count)
                moduleScrollTarget = moduleScroll
                uiDirty = true
            } else if (draggingWindow) {
                panelX = mx.toFloat() - grabDx
                panelY = my.toFloat() - grabDy
            }
        } else if (!mouseDown && wasMouseDown) {
            if (activeSlider != null) {
                activeSlider = null
                activeSliderModule = null
                ConfigStore.save(session.configPath, config)
                revision++
                uiDirty = true
            }
            if (draggingWindow) {
                draggingWindow = false
                config.overlayX = panelX.roundToInt()
                config.overlayY = panelY.roundToInt()
                ConfigStore.save(session.configPath, config)
            }
            if (draggingModuleScroll) {
                draggingModuleScroll = false
                uiDirty = true
            }
            if (draggingDetailScroll) {
                draggingDetailScroll = false
                uiDirty = true
            }
        }
        wasMouseDown = mouseDown

        // Save GL state, draw the overlay, restore GL state.
        val prevProgram = gl.glGetInteger(GlBridge.GL_CURRENT_PROGRAM)
        val prevVao = gl.glGetInteger(GlBridge.GL_VERTEX_ARRAY_BINDING)
        val prevVbo = gl.glGetInteger(GlBridge.GL_ARRAY_BUFFER_BINDING)
        val prevActiveTex = gl.glGetInteger(GlBridge.GL_ACTIVE_TEXTURE)
        val prevTex = gl.glGetInteger(GlBridge.GL_TEXTURE_BINDING_2D)
        val prevBlend = gl.glIsEnabled(GlBridge.GL_BLEND)
        val prevCull = gl.glIsEnabled(GlBridge.GL_CULL_FACE)
        val prevDepth = gl.glIsEnabled(GlBridge.GL_DEPTH_TEST)
        val prevScissor = gl.glIsEnabled(GlBridge.GL_SCISSOR_TEST)
        val prevBlendSrc = gl.glGetInteger(GlBridge.GL_BLEND_SRC_RGB)
        val prevBlendDst = gl.glGetInteger(GlBridge.GL_BLEND_DST_RGB)
        val prevSampler = gl.glGetInteger(GlBridge.GL_SAMPLER_BINDING)
        gl.glGetIntegerv(GlBridge.GL_VIEWPORT, savedViewport)

        try {
            // Initialize our GL objects only after Minecraft's state was saved,
            // so the finally block restores the game's state, not our own.
            if (!initialized) {
                initGl()
                initialized = true
            }
            gl.glViewport(0, 0, fbW, fbH)
            gl.glDisable(GlBridge.GL_DEPTH_TEST)
            gl.glDisable(GlBridge.GL_CULL_FACE)
            gl.glDisable(GlBridge.GL_SCISSOR_TEST)
            gl.glEnable(GlBridge.GL_BLEND)
            gl.glBlendFunc(GlBridge.GL_SRC_ALPHA, GlBridge.GL_ONE_MINUS_SRC_ALPHA)
            gl.glActiveTexture(GlBridge.GL_TEXTURE0)
            gl.glUseProgram(program)
            gl.glBindVertexArray(vao)
            gl.glBindBuffer(GlBridge.GL_ARRAY_BUFFER, vbo)
            gl.glUniform2f(uResolution, winW.toFloat(), winH.toFloat())
            gl.glUniform1i(uTex, 0)
            // Drop any sampler object bound to texture unit 0 by the game.
            gl.glBindSampler(0, 0)

            renderUi(
                panelX, panelY, fitScale,
                fbW.toFloat() / winW.toFloat(),
                fbH.toFloat() / winH.toFloat()
            )
        } finally {
            gl.glBindVertexArray(prevVao)
            gl.glBindBuffer(GlBridge.GL_ARRAY_BUFFER, prevVbo)
            gl.glActiveTexture(prevActiveTex)
            gl.glBindTexture(GlBridge.GL_TEXTURE_2D, prevTex)
            gl.glBindSampler(0, prevSampler)
            gl.glUseProgram(prevProgram)
            gl.glViewport(savedViewport[0], savedViewport[1], savedViewport[2], savedViewport[3])
            gl.glBlendFunc(prevBlendSrc, prevBlendDst)
            if (prevBlend) gl.glEnable(GlBridge.GL_BLEND) else gl.glDisable(GlBridge.GL_BLEND)
            if (prevCull) gl.glEnable(GlBridge.GL_CULL_FACE) else gl.glDisable(GlBridge.GL_CULL_FACE)
            if (prevDepth) gl.glEnable(GlBridge.GL_DEPTH_TEST) else gl.glDisable(GlBridge.GL_DEPTH_TEST)
            if (prevScissor) gl.glEnable(GlBridge.GL_SCISSOR_TEST) else gl.glDisable(GlBridge.GL_SCISSOR_TEST)
        }
    }

    fun closeAndRestoreCursor(window: Long, forceVisible: Boolean = false) {
        isOpen = false
        draggingWindow = false
        draggingModuleScroll = false
        draggingDetailScroll = false
        detailScroll = 0f
        activeSlider = null
        activeSliderModule = null
        capturingKeybind = false
        friendInput = null
        searchQuery = ""
        searchFocused = false
        hoverFriend = -1
        openProgress = 0f
        InputHooks.uninstall()
        restoreCursorIfNeeded(window, forceVisible)
        uiDirty = true
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        InputHooks.uninstall()
        runCatching {
            if (program != 0) gl.glDeleteProgram(program)
            if (vao != 0) gl.glDeleteVertexArrays(vao)
            if (vbo != 0) gl.glDeleteBuffers(vbo)
            if (uiTex != 0) gl.glDeleteTextures(uiTex)
            if (whiteTex != 0) gl.glDeleteTextures(whiteTex)
        }
        program = 0
        vao = 0
        vbo = 0
        uiTex = 0
        whiteTex = 0
    }

    private fun restoreCursorIfNeeded(window: Long, forceVisible: Boolean = false) {
        if (forceVisible) {
            // Detaching must leave a visible, free cursor for the game window.
            runCatching { gl.setCursorMode(window, GlBridge.GLFW_CURSOR_NORMAL) }
            cursorWasOverridden = false
            savedCursorMode = null
            return
        }
        if (cursorWasOverridden) {
            val restore = savedCursorMode
            if (restore != null) {
                gl.setCursorMode(window, restore)
            }
            cursorWasOverridden = false
            savedCursorMode = null
        }
    }

    private fun isFocused(@Suppress("UNUSED_PARAMETER") window: Long): Boolean {
        val myPid = ProcessHandle.current().pid().toInt()
        return Keyboard.foregroundProcessId() == myPid
    }

    // ------------------------------------------------------------------
    // Hit testing / config updates
    // ------------------------------------------------------------------

    private fun selectedSection(): Section =
        ModuleCatalog.section(config.section) ?: ModuleCatalog.sections.first()

    private fun selectedModule(section: Section): Module =
        ModuleCatalog.module(section.id, config.module) ?: section.modules.first()

    private fun navIndexAt(lx: Float, ly: Float): Int? {
        for (i in 0 until ModuleCatalog.navCount) {
            if (UiLayout.navRect(i).contains(lx, ly)) return i
        }
        return null
    }

    private fun moduleIndexAt(modules: List<Module>, lx: Float, ly: Float, scroll: Float): Int? {
        if (!UiLayout.moduleViewport.contains(lx, ly)) return null
        for (i in modules.indices) {
            if (UiLayout.moduleRect(i, scroll).contains(lx, ly)) return i
        }
        return null
    }

    private fun settingRowAt(module: Module, lx: Float, ly: Float, scroll: Float): SettingRow? {
        if (!UiLayout.detailViewport.contains(lx, ly)) return null
        return UiLayout.settingsRows(module, scroll).firstOrNull { it.rect.contains(lx, ly) }
    }

    private fun selectNav(index: Int) {
        val item = ModuleCatalog.navItem(index) ?: return
        val targetSection = ModuleCatalog.section(item.sectionId) ?: return
        val targetModule = item.moduleId?.let { ModuleCatalog.module(targetSection.id, it) }
            ?: targetSection.modules.first()
        if (config.section != targetSection.id || config.module != targetModule.id) {
            if (config.section != targetSection.id) {
                moduleScroll = 0f
                moduleScrollTarget = 0f
            }
            detailScroll = 0f
            config.section = targetSection.id
            config.module = targetModule.id
            markChanged(save = true)
        }
    }

    private fun handleSettingPress(module: Module, row: SettingRow, lx: Float, ly: Float) {
        when (val setting = row.setting) {
            is Setting.Toggle -> {
                if (row.rect.contains(lx, ly)) {
                    config.setBool(module, setting, !config.bool(module, setting))
                    markChanged(save = true)
                }
            }
            is Setting.Dropdown -> {
                if (UiLayout.dropdownRect(row).contains(lx, ly)) {
                    val next = (config.optionIndex(module, setting) + 1) % setting.options.size
                    config.setOptionIndex(module, setting, next)
                    markChanged(save = true)
                }
            }
            is Setting.Keybind -> {
                if (UiLayout.keybindRect(row).contains(lx, ly)) {
                    capturingKeybind = true
                    uiDirty = true
                }
            }
            is Setting.Swatch -> {
                if (UiLayout.swatchHit(row).contains(lx, ly)) {
                    val next = (config.swatchIndex(module, setting) + 1) % ModuleCatalog.swatches.size
                    config.setSwatchIndex(module, setting, next)
                    markChanged(save = true)
                }
            }
            is Setting.Slider -> {
                if (UiLayout.sliderHit(row).contains(lx, ly)) {
                    activeSlider = setting
                    activeSliderModule = module
                    config.setNumber(module, setting, UiLayout.sliderValueAt(row, setting, lx))
                    revision++
                    uiDirty = true
                }
            }
            is Setting.Action -> {
                if (UiLayout.actionRect(row).contains(lx, ly)) {
                    performAction(module, setting.id)
                }
            }
        }
    }

    private fun performAction(module: Module, actionId: String) {
        when (module.id) {
            "configs" -> when (actionId) {
                "save" -> {
                    ConfigStore.save(session.configPath, config)
                    setNotice("Config saved")
                }
                "load" -> {
                    val loaded = ConfigStore.load(session.configPath)
                    config.loadFrom(loaded)
                    resetInteractionState()
                    panelX = -1f
                    panelY = -1f
                    setNotice("Config loaded")
                    markChanged(save = false)
                }
                "reset" -> {
                    config.resetToDefaults()
                    ConfigStore.save(session.configPath, config)
                    resetInteractionState()
                    panelX = -1f
                    panelY = -1f
                    setNotice("Config reset to defaults")
                    markChanged(save = false)
                }
            }
            "friends" -> if (actionId == "add") {
                if (friendInput == null) {
                    friendInput = ""
                    uiDirty = true
                } else {
                    commitFriendInput()
                }
            }
        }
    }

    /** Cancels in-progress edits after Configs -> Load / Reset replaced the config. */
    private fun resetInteractionState() {
        capturingKeybind = false
        friendInput = null
        searchQuery = ""
        searchFocused = false
        hoverNav = null
        hoverModule = null
        hoverSetting = null
        hoverDetach = false
        hoverScrollbar = false
        hoverFriend = -1
        activeSlider = null
        activeSliderModule = null
        draggingWindow = false
        draggingModuleScroll = false
        draggingDetailScroll = false
        hoverDetailScrollbar = false
        moduleScroll = 0f
        moduleScrollTarget = 0f
        detailScroll = 0f
    }

    /**
     * Handles keys while the Friends name field is active. Returns the keys
     * that were consumed as text input so the overlay keybind can still close
     * the menu unless the bound key is itself being typed.
     */
    private fun handleFriendTyping(pressedCodes: List<Int>): Set<Int> {
        val consumed = HashSet<Int>()
        if (friendInput == null) return consumed
        for (vk in pressedCodes) {
            val current = friendInput ?: return consumed
            when (vk) {
                0x1B -> {
                    consumed.add(vk)
                    friendInput = null
                    uiDirty = true
                    return consumed
                }
                0x0D -> {
                    consumed.add(vk)
                    commitFriendInput()
                    return consumed
                }
                0x08 -> {
                    consumed.add(vk)
                    if (current.isNotEmpty()) {
                        friendInput = current.dropLast(1)
                        uiDirty = true
                    }
                }
                else -> {
                    val ch = friendChar(vk)
                    if (ch != null) {
                        consumed.add(vk)
                        if (current.length < MAX_FRIEND_NAME) {
                            friendInput = current + ch
                            uiDirty = true
                        }
                    }
                }
            }
        }
        return consumed
    }

    /** Handles keys while the middle-column search field is focused. */
    private fun handleSearchTyping(pressedCodes: List<Int>): Set<Int> {
        val consumed = HashSet<Int>()
        for (vk in pressedCodes) {
            when (vk) {
                0x1B -> {
                    consumed.add(vk)
                    if (searchQuery.isNotEmpty()) {
                        searchQuery = ""
                        resetModuleScroll()
                    } else {
                        searchFocused = false
                    }
                    uiDirty = true
                }
                0x0D -> {
                    consumed.add(vk)
                    searchFocused = false
                    uiDirty = true
                }
                0x08 -> {
                    consumed.add(vk)
                    if (searchQuery.isNotEmpty()) {
                        searchQuery = searchQuery.dropLast(1)
                        resetModuleScroll()
                        uiDirty = true
                    }
                }
                0x2E -> {
                    consumed.add(vk)
                    if (searchQuery.isNotEmpty()) {
                        searchQuery = ""
                        resetModuleScroll()
                        uiDirty = true
                    }
                }
                else -> {
                    val ch = friendChar(vk)
                    if (ch != null) {
                        consumed.add(vk)
                        if (searchQuery.length < MAX_SEARCH_LENGTH) {
                            searchQuery += ch
                            resetModuleScroll()
                            uiDirty = true
                        }
                    }
                }
            }
        }
        return consumed
    }

    private fun resetModuleScroll() {
        moduleScroll = 0f
        moduleScrollTarget = 0f
    }

    /** Clears the search text/focus; optionally returns the module list to the top. */
    private fun clearSearchState(resetScroll: Boolean) {
        val changed = searchQuery.isNotEmpty() || searchFocused
        searchQuery = ""
        searchFocused = false
        if (resetScroll) resetModuleScroll()
        if (changed) uiDirty = true
    }

    private fun friendChar(vk: Int): Char? {
        val shift = Keyboard.isDown(0xA0) || Keyboard.isDown(0xA1)
        return when {
            vk in 0x41..0x5A -> {
                val lower = ('a' + (vk - 0x41))
                if (shift) lower.uppercaseChar() else lower
            }
            vk in 0x30..0x39 -> '0' + (vk - 0x30)
            vk == 0x20 -> ' '
            vk == 0xBD -> if (shift) '_' else '-'
            vk == 0xBE -> if (shift) ':' else '.'
            else -> null
        }
    }

    private fun commitFriendInput() {
        val name = friendInput?.trim().orEmpty().take(MAX_FRIEND_NAME)
        friendInput = null
        hoverFriend = -1
        uiDirty = true
        if (name.isEmpty()) return
        if (config.friends.any { it.equals(name, ignoreCase = true) }) {
            setNotice("$name is already in your friends list")
            return
        }
        config.friends.add(name)
        ConfigStore.save(session.configPath, config)
        markChanged(save = false)
        setNotice("Added $name")
    }

    private fun removeFriendAt(index: Int) {
        val name = config.friends.toList().getOrNull(index) ?: return
        config.friends.remove(name)
        hoverFriend = -1
        ConfigStore.save(session.configPath, config)
        markChanged(save = false)
        setNotice("Removed $name")
    }

    private fun setNotice(text: String) {
        notice = text
        noticeUntilNanos = System.nanoTime() + 2_500_000_000L
        uiDirty = true
    }

    private fun markChanged(save: Boolean) {
        revision++
        uiDirty = true
        if (save) ConfigStore.save(session.configPath, config)
    }

    // ------------------------------------------------------------------
    // OpenGL initialization
    // ------------------------------------------------------------------

    private fun initGl() {
        val vs = compileShader(GlBridge.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GlBridge.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        val prog = gl.glCreateProgram()
        gl.glAttachShader(prog, vs)
        gl.glAttachShader(prog, fs)
        gl.glBindAttribLocation(prog, 0, "aPos")
        gl.glBindAttribLocation(prog, 1, "aUV")
        gl.glLinkProgram(prog)
        if (gl.glGetProgrami(prog, GlBridge.GL_LINK_STATUS) == 0) {
            val log = gl.glGetProgramInfoLog(prog)
            gl.glDeleteShader(vs)
            gl.glDeleteShader(fs)
            gl.glDeleteProgram(prog)
            throw IllegalStateException("Overlay shader link failed: $log")
        }
        gl.glDeleteShader(vs)
        gl.glDeleteShader(fs)
        program = prog

        uResolution = gl.glGetUniformLocation(prog, "uResolution")
        uTint = gl.glGetUniformLocation(prog, "uTint")
        uTex = gl.glGetUniformLocation(prog, "uTex")

        vao = gl.glGenVertexArrays()
        vbo = gl.glGenBuffers()
        gl.glBindVertexArray(vao)
        gl.glBindBuffer(GlBridge.GL_ARRAY_BUFFER, vbo)
        gl.glEnableVertexAttribArray(0)
        gl.glVertexAttribPointer(0, 2, GlBridge.GL_FLOAT, false, 16, 0L)
        gl.glEnableVertexAttribArray(1)
        gl.glVertexAttribPointer(1, 2, GlBridge.GL_FLOAT, false, 16, 8L)

        // 1x1 white texture used for the Silent Aim indicator square.
        val pixel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        pixel.put(255.toByte()).put(255.toByte()).put(255.toByte()).put(255.toByte()).flip()
        gl.withCleanUnpackState {
            whiteTex = gl.glGenTextures()
            gl.glBindTexture(GlBridge.GL_TEXTURE_2D, whiteTex)
            gl.glTexParameteri(GlBridge.GL_TEXTURE_2D, GlBridge.GL_TEXTURE_MIN_FILTER, GlBridge.GL_NEAREST)
            gl.glTexParameteri(GlBridge.GL_TEXTURE_2D, GlBridge.GL_TEXTURE_MAG_FILTER, GlBridge.GL_NEAREST)
            gl.glTexParameteri(GlBridge.GL_TEXTURE_2D, GlBridge.GL_TEXTURE_WRAP_S, GlBridge.GL_CLAMP_TO_EDGE)
            gl.glTexParameteri(GlBridge.GL_TEXTURE_2D, GlBridge.GL_TEXTURE_WRAP_T, GlBridge.GL_CLAMP_TO_EDGE)
            gl.glTexImage2D(GlBridge.GL_TEXTURE_2D, 0, GlBridge.GL_RGBA, 1, 1, 0, GlBridge.GL_RGBA, GlBridge.GL_UNSIGNED_BYTE, pixel)
        }

        ZordyxAgent.log("Internal OpenGL overlay initialized (single-texture UI, skin=${skin != null})")
    }

    /**
     * Draws the Silent Aim indicator: a small green square just above the
     * crosshair while a target is locked. Called every frame after [onFrame]
     * when the overlay is closed; keeps all GL state it touches.
     */
    fun drawAimIndicator(window: Long, active: Boolean) {
        if (disposed || !active || isOpen) return
        val (winW, winH) = gl.getWindowSize(window)
        val (fbW, fbH) = gl.getFramebufferSize(window)
        if (winW <= 0 || winH <= 0 || fbW <= 0 || fbH <= 0) return

        val prevProgram = gl.glGetInteger(GlBridge.GL_CURRENT_PROGRAM)
        val prevVao = gl.glGetInteger(GlBridge.GL_VERTEX_ARRAY_BINDING)
        val prevVbo = gl.glGetInteger(GlBridge.GL_ARRAY_BUFFER_BINDING)
        val prevActiveTex = gl.glGetInteger(GlBridge.GL_ACTIVE_TEXTURE)
        val prevTex = gl.glGetInteger(GlBridge.GL_TEXTURE_BINDING_2D)
        val prevBlend = gl.glIsEnabled(GlBridge.GL_BLEND)
        val prevCull = gl.glIsEnabled(GlBridge.GL_CULL_FACE)
        val prevDepth = gl.glIsEnabled(GlBridge.GL_DEPTH_TEST)
        val prevScissor = gl.glIsEnabled(GlBridge.GL_SCISSOR_TEST)
        val prevBlendSrc = gl.glGetInteger(GlBridge.GL_BLEND_SRC_RGB)
        val prevBlendDst = gl.glGetInteger(GlBridge.GL_BLEND_DST_RGB)
        val prevSampler = gl.glGetInteger(GlBridge.GL_SAMPLER_BINDING)
        gl.glGetIntegerv(GlBridge.GL_VIEWPORT, savedViewport)
        try {
            if (!initialized) {
                initGl()
                initialized = true
            }
            if (whiteTex == 0 || program == 0) return
            gl.glViewport(0, 0, fbW, fbH)
            gl.glDisable(GlBridge.GL_DEPTH_TEST)
            gl.glDisable(GlBridge.GL_CULL_FACE)
            gl.glDisable(GlBridge.GL_SCISSOR_TEST)
            gl.glEnable(GlBridge.GL_BLEND)
            gl.glBlendFunc(GlBridge.GL_SRC_ALPHA, GlBridge.GL_ONE_MINUS_SRC_ALPHA)
            gl.glActiveTexture(GlBridge.GL_TEXTURE0)
            gl.glUseProgram(program)
            gl.glBindVertexArray(vao)
            gl.glBindBuffer(GlBridge.GL_ARRAY_BUFFER, vbo)
            gl.glUniform2f(uResolution, winW.toFloat(), winH.toFloat())
            gl.glUniform1i(uTex, 0)
            gl.glBindSampler(0, 0)
            gl.glBindTexture(GlBridge.GL_TEXTURE_2D, whiteTex)
            gl.glUniform4f(uTint, 0.35f, 1.0f, 0.55f, 0.9f)
            val size = 10f
            emitQuad(winW * 0.5f - size * 0.5f, winH * 0.5f - size * 0.5f, size, size, 0f, 0f, 1f, 1f)
        } finally {
            gl.glBindVertexArray(prevVao)
            gl.glBindBuffer(GlBridge.GL_ARRAY_BUFFER, prevVbo)
            gl.glActiveTexture(prevActiveTex)
            gl.glBindTexture(GlBridge.GL_TEXTURE_2D, prevTex)
            gl.glBindSampler(0, prevSampler)
            gl.glUseProgram(prevProgram)
            gl.glViewport(savedViewport[0], savedViewport[1], savedViewport[2], savedViewport[3])
            gl.glBlendFunc(prevBlendSrc, prevBlendDst)
            if (prevBlend) gl.glEnable(GlBridge.GL_BLEND) else gl.glDisable(GlBridge.GL_BLEND)
            if (prevCull) gl.glEnable(GlBridge.GL_CULL_FACE) else gl.glDisable(GlBridge.GL_CULL_FACE)
            if (prevDepth) gl.glEnable(GlBridge.GL_DEPTH_TEST) else gl.glDisable(GlBridge.GL_DEPTH_TEST)
            if (prevScissor) gl.glEnable(GlBridge.GL_SCISSOR_TEST) else gl.glDisable(GlBridge.GL_SCISSOR_TEST)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = gl.glCreateShader(type)
        gl.glShaderSource(shader, src)
        gl.glCompileShader(shader)
        if (gl.glGetShaderi(shader, GlBridge.GL_COMPILE_STATUS) == 0) {
            val log = gl.glGetShaderInfoLog(shader)
            gl.glDeleteShader(shader)
            throw IllegalStateException("Overlay shader compile failed: $log")
        }
        return shader
    }

    // ------------------------------------------------------------------
    // UI texture + drawing
    // ------------------------------------------------------------------

    private fun renderUi(ox: Float, oy: Float, s: Float, dpiX: Float, dpiY: Float) {
        val dpi = ((dpiX + dpiY) * 0.5f).coerceIn(0.5f, 3f)
        val renderScale = (s * dpi).coerceIn(0.4f, 2.2f)
        val module = selectedModule(selectedSection())
        val activeId = activeSlider?.takeIf { activeSliderModule == module }?.id
        val scrollbarActive = draggingModuleScroll || hoverScrollbar || draggingDetailScroll || hoverDetailScrollbar

        if (!hasRendered || revision != lastRevision ||
            hoverNav != lastHoverNav || hoverModule != lastHoverModule ||
            hoverSetting != lastHoverSetting || hoverDetach != lastHoverDetach ||
            hoverFriend != lastHoverFriend || friendInput != lastFriendInput ||
            searchQuery != lastSearchQuery || searchFocused != lastSearchFocused ||
            notice != lastNotice ||
            activeId != lastActiveSetting || abs(renderScale - lastRenderScale) > 0.001f ||
            abs(moduleScroll - lastModuleScroll) > 0.01f ||
            abs(detailScroll - lastDetailScroll) > 0.01f || scrollbarActive != lastScrollbarActive ||
            capturingKeybind != lastCapturingKeybind
        ) {
            uiDirty = true
        }

        if (uiDirty || uiTex == 0) {
            lastRevision = revision
            lastHoverNav = hoverNav
            lastHoverModule = hoverModule
            lastHoverSetting = hoverSetting
            lastHoverDetach = hoverDetach
            lastHoverFriend = hoverFriend
            lastFriendInput = friendInput
            lastSearchQuery = searchQuery
            lastSearchFocused = searchFocused
            lastNotice = notice
            lastActiveSetting = activeId
            lastRenderScale = renderScale
            lastModuleScroll = moduleScroll
            lastDetailScroll = detailScroll
            lastScrollbarActive = scrollbarActive
            lastCapturingKeybind = capturingKeybind

            val image = UiRenderer(
                session, config, skin,
                UiVisualState(
                    hoverNav = hoverNav,
                    hoverModule = hoverModule,
                    hoverDetach = hoverDetach,
                    hoverSetting = hoverSetting,
                    activeSetting = activeId,
                    moduleScroll = moduleScroll,
                    scrollbarActive = scrollbarActive,
                    capturingKeybind = capturingKeybind,
                    hoverFriend = hoverFriend,
                    friendInput = friendInput,
                    searchQuery = searchQuery,
                    searchFocused = searchFocused,
                    notice = notice,
                    detailScroll = detailScroll
                )
            ).render(renderScale.toDouble())
            uploadUi(image)
            uiDirty = false
            hasRendered = true
        }

        val progress = if (animationsEnabled()) openProgress.coerceIn(0f, 1f) else 1f
        val eased = 1f - (1f - progress) * (1f - progress) * (1f - progress)
        val slide = (1f - eased) * 18f * s
        gl.glBindTexture(GlBridge.GL_TEXTURE_2D, uiTex)
        gl.glUniform4f(uTint, 1f, 1f, 1f, eased)
        emitQuad(ox, oy + slide, UiLayout.WIDTH * s, UiLayout.HEIGHT * s, 0f, 0f, 1f, 1f)
    }

    private fun uploadUi(image: BufferedImage) {
        val w = image.width
        val h = image.height
        val argb = IntArray(w * h)
        image.getRGB(0, 0, w, h, argb, 0, w)

        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        for (p in argb) {
            buf.put(((p shr 16) and 0xFF).toByte())
            buf.put(((p shr 8) and 0xFF).toByte())
            buf.put((p and 0xFF).toByte())
            buf.put(((p ushr 24) and 0xFF).toByte())
        }
        buf.flip()

        gl.withCleanUnpackState {
            if (uiTex == 0) {
                uiTex = gl.glGenTextures()
            }
            gl.glBindTexture(GlBridge.GL_TEXTURE_2D, uiTex)
            gl.glPixelStorei(GlBridge.GL_UNPACK_ALIGNMENT, 1)
            gl.glTexParameteri(GlBridge.GL_TEXTURE_2D, GlBridge.GL_TEXTURE_MIN_FILTER, GlBridge.GL_LINEAR)
            gl.glTexParameteri(GlBridge.GL_TEXTURE_2D, GlBridge.GL_TEXTURE_MAG_FILTER, GlBridge.GL_LINEAR)
            gl.glTexParameteri(GlBridge.GL_TEXTURE_2D, GlBridge.GL_TEXTURE_WRAP_S, GlBridge.GL_CLAMP_TO_EDGE)
            gl.glTexParameteri(GlBridge.GL_TEXTURE_2D, GlBridge.GL_TEXTURE_WRAP_T, GlBridge.GL_CLAMP_TO_EDGE)
            gl.glTexImage2D(
                GlBridge.GL_TEXTURE_2D, 0, GlBridge.GL_RGBA,
                w, h, 0,
                GlBridge.GL_RGBA, GlBridge.GL_UNSIGNED_BYTE, buf
            )
        }
    }

    private fun emitQuad(x: Float, y: Float, w: Float, h: Float, u0: Float, v0: Float, u1: Float, v1: Float) {
        val x2 = x + w
        val y2 = y + h
        quadBuf.clear()
        quadBuf.put(x).put(y).put(u0).put(v0)
        quadBuf.put(x2).put(y).put(u1).put(v0)
        quadBuf.put(x2).put(y2).put(u1).put(v1)
        quadBuf.put(x).put(y).put(u0).put(v0)
        quadBuf.put(x2).put(y2).put(u1).put(v1)
        quadBuf.put(x).put(y2).put(u0).put(v1)
        quadBuf.flip()
        gl.glBufferData(GlBridge.GL_ARRAY_BUFFER, quadBuf, GlBridge.GL_STREAM_DRAW)
        gl.glDrawArrays(GlBridge.GL_TRIANGLES, 0, 6)
    }

    companion object {
        private const val TRACK_TOP = 104f
        private const val TRACK_HEIGHT = 480f
        private const val MAX_FRIEND_NAME = 16
        private const val MAX_SEARCH_LENGTH = 32

        private const val VERTEX_SHADER = """
            #version 150 core
            in vec2 aPos;
            in vec2 aUV;
            uniform vec2 uResolution;
            out vec2 vUV;
            void main() {
                vUV = aUV;
                vec2 ndc = (aPos / uResolution) * 2.0 - 1.0;
                gl_Position = vec4(ndc.x, -ndc.y, 0.0, 1.0);
            }
        """

        private const val FRAGMENT_SHADER = """
            #version 150 core
            in vec2 vUV;
            out vec4 fragColor;

            uniform vec4 uTint;
            uniform sampler2D uTex;

            void main() {
                vec4 texel = texture(uTex, vUV);
                float a = texel.a * uTint.a;
                if (a < 0.002) discard;
                fragColor = vec4(texel.rgb * uTint.rgb, a);
            }
        """
    }
}
