# Zordyx Client

A Rust Windows launcher plus a Kotlin/Java overlay for **Minecraft 1.21.11 running Fabric Loader**. The overlay is a glass-style ClickGUI drawn directly inside the game window: player skin head tile, player card, Main/General sidebar, searchable module list and a settings panel for the selected module. **Aim Assist** and **Silent Aim** are working combat modules; every other module is UI-only.

## Download

Grab the latest Windows executable from GitHub Releases:

- https://github.com/Deeploper/zordyx-client/releases/latest

The release asset is `Zordyx-Client.exe`, built automatically by GitHub Actions on a Windows runner. The Kotlin/Java agent jar and a tiny Java attach runtime are embedded inside the exe, so the release is a single file.

## Usage

1. Launch **Minecraft 1.21.11 with Fabric** and join a world.
2. Run `Zordyx-Client.exe` on 64-bit Windows 10/11.
3. Select the `Minecraft 1.21.11 ...` window in the list (other versions are rejected).
4. Click **Inject**.
5. Press **Right Alt** while Minecraft is focused to open or close the overlay.
6. Click a section in the sidebar (Combat, Visuals, Utility, Network, Donut SMP, Other) or a General entry (Settings, Themes, Configs, Friends, HUD). **Left click** a module in the middle list to open its settings, and **right click** it to enable/disable it. Use the scrollbar or the mouse wheel to scroll long lists. Click the **Search** box and type to filter modules across every section; click a result to jump to it, `Esc` clears, and the `x` icon clears the query.
7. Change settings in the right panel: click a toggle, click a dropdown to cycle its options, click a colour swatch to cycle colours, drag a slider. In **Settings**, click **Open Keybind** and press any key to rebind the menu key; **Animations** toggles the open/scroll animations; **Glass Background** switches between frosted glass and a flat dark panel. **Themes** changes the palette/opacity, **Configs** saves, loads or resets `config.json`, and **Friends** lets you type a name with **Add Friend** and remove entries with the `x` button.
8. While the overlay is open, mouse and keyboard input is blocked from the game window so the game behind it does not move or react, while the physical mouse cursor keeps moving normally for the overlay. Drag any empty area of the overlay to move it. Click **Detach** at the bottom of the sidebar to unload the overlay without closing Minecraft.

## What the overlay shows

- **Sidebar**: the active Minecraft account's skin head filling the logo tile (the blue key logo is the fallback), the player card with the same skin face, the account username and `UID Premium / Online` or `UID Cracked / Offline` account type, the Main / General navigation and the Detach button.
- **Main sections**: Combat, Visuals, Utility, Network, Donut SMP, Other. **General**: Settings, Themes, Configs, Friends, HUD.
- **Module list**: all modules from `Modules.md` as UI-only entries (Aim Assist, Silent Aim, Kill Aura, Chams, Scaffold, Backtrack, Light Detector, FPS Optimizer, Donut SMP Region Map and more); the selected module is highlighted, enabled modules show a green check, and long lists scroll with the scrollbar or mouse wheel.
- **Settings panel**: the selected module's title, the keybind hint (`Right Alt`) and its controls (toggles, dropdowns, sliders, colour swatches).

Rendering: the whole UI is painted with Java2D into one ARGB image, uploaded as a single RGBA texture and drawn as one quad on Minecraft's render thread. No Swing window, no glyph atlas.

## Config

`config.json` is created on first inject at:

```
%APPDATA%\ZordyxClient\config.json
```

Default contents:

```json
{
  "keybind": "Right Alt",
  "section": "combat",
  "module": "aimassist",
  "overlayX": null,
  "overlayY": null,
  "values": {},
  "enabled": [],
  "friends": []
}
```

The overlay writes back the selected section/module, every changed setting value (`values`), right-click enabled modules (`enabled`), the Friends list, and the dragged window position. Runtime files (embedded agent, attach runtime, downloaded skin, `agent.log`) live in `%LOCALAPPDATA%\ZordyxClient\`.

## How injection works

1. **Rust launcher (`src/injector.rs`)**
   - Detects visible Minecraft windows with Win32 `EnumWindows` + `QueryFullProcessImageNameW` (`src/minecraft.rs`). Only `javaw.exe` / `java.exe` windows are accepted.
   - Accepts a window whose title version is exactly `1.21.11`; OneClient windows skip the version check.
   - Reads the active account from OneClient's `%APPDATA%\Polyfrost\OneClient\auth.json` first, then the official launcher's `%APPDATA%\.minecraft\launcher_accounts.json` (`src/profile.rs`). Offline accounts are labelled **Cracked / Offline** and Microsoft/Mojang accounts **Premium / Online**. Resolves the skin through Mojang's session server (with a name-based fallback for cracked accounts) and downloads it with `curl.exe`. The injected agent repeats the same account/skin lookup from Kotlin as a safety net.
   - Writes `config.json` defaults, unpacks the embedded agent jar and embedded `jlink` attach runtime to `%LOCALAPPDATA%\ZordyxClient\`, then runs a small Java `AttachHelper` with the embedded Java 21 runtime.
   - Existing-injection detection: the agent writes `session\attached-<pid>.json` while loaded. The launcher checks this marker on every scan (and after Inject/Detach) to show **Injected** and the **Detach** button instead of Inject.
   - Detach: the launcher writes `session\detach-<pid>.flag`; the overlay sees it within a few frames, disposes the GL overlay, releases input hooks, guarantees a visible cursor mode and deletes the marker. The Detach button inside the overlay calls the same shutdown path directly. Either way Minecraft keeps running, and the launcher can inject again afterwards.
2. **Java/Attach helper (`agent/src/main/java/.../AttachHelper.java`, `Agent.java`)**
   - Uses the JVM Attach API (`jdk.attach`) to call `loadAgent` on the selected Minecraft PID.
   - `Agent` checks via `Instrumentation` that Fabric Loader classes are loaded in the target JVM before starting the UI.
3. **Kotlin overlay (`agent/src/main/kotlin/...`)**
   - `ZordyxAgent.kt` hooks `GLFW.glfwSwapBuffers` through ASM (`SwapHook.kt`) and polls keys with JNA (`KeyPoll.kt`, `GetAsyncKeyState`, `GetForegroundWindow`).
   - `ModuleCatalog.kt` defines sections, modules and settings; `Config.kt` loads/saves `config.json`; `UiLayout.kt` holds shared geometry; `UiRenderer.kt` paints the glass UI with Java2D; `InternalOverlay.kt` uploads the image, draws it with LWJGL and handles mouse/key input.
   - `fabric.mod.json` declares the target dependency (`minecraft` `1.21.11`) in case the jar is inspected by Fabric tooling; the jar is loaded dynamically as a Java agent rather than at game startup.
   - `AimMath.kt` holds the pure aim math; `McBridge.kt` reaches Minecraft 1.21.11 Fabric classes (intermediary runtime names) by reflection; `CombatRuntime.kt` runs Aim Assist each frame and Silent Aim on attack; `CombatHooks.kt` hooks `MinecraftClient.doAttack()` and `Input.tick()` with ASM.

## Combat modules

Right click a module in the list to enable it; right click again to disable it.

- **Aim Assist**: turns the real camera toward the best target. Settings: Mode (Simple = constant turn rate, Adaptive = proportional step, Blatant = instant snap), Target Settings (Players / Mobs / Animals), Require Mouse Down, Strafe Increase, Check Block Break with Break Blocks Whitelist, Aim Vertically, Vertical Speed, Horizontal Speed, Max Angle, Distance, Limit to Items, Target Area (Center / Closest) and Target Mode (Distance / Yaw / Armor / Threat / Health). Friends are skipped.
- **Silent Aim**: keeps the camera still. On attack it sends a look packet with the spoofed rotation, attacks the best target inside range, swings the hand and resets the attack cooldown, then restores the camera. Settings: Movement (Proper = no sprint, Slow = 60% movement, None = untouched), 3rd Person Aim View (turns the visible model toward the target in third person), Aim Indicator (small green marker at the crosshair while locked), Use Reach (takes the range from the Reach module) and Use Hitboxes (grows the target box with the Hitboxes module size and Players/Mobs toggles).

Both modules pause while the overlay is open or a game screen is shown.

## Build and release

GitHub Actions workflow: `.github/workflows/release.yml`.

- Automatic: push a tag such as `v0.2.0`.
- Manual: **Actions → Build and Release Windows EXE → Run workflow**, enter a version tag.

Pipeline steps:

1. Install Temurin JDK 21 and Gradle 8.10.2.
2. `gradle --no-daemon clean jar` in `agent/` builds the fat agent jar (Kotlin stdlib + Gson + JNA, `Agent-Class` manifest).
3. `jlink` creates a minimal Java runtime with `java.base,jdk.attach`; both jar and runtime zip are placed in `embedded/` before Cargo compiles so `include_bytes!` can embed them.
4. `cargo test --locked` and `cargo build --release --locked` build the Rust launcher on `x86_64-pc-windows-msvc`.
5. The exe is staged as `Zordyx-Client.exe` and published to GitHub Releases.

To build locally with JDK 21, Gradle, and a normal Rust MSVC toolchain:

```powershell
cd agent
gradle --no-daemon clean jar
cd ..
New-Item -ItemType Directory -Force embedded | Out-Null
Copy-Item agent\build\libs\zordyx-agent.jar embedded\zordyx-agent.jar
# create embedded\attach-runtime.zip using jlink as in the workflow
cargo test --locked
cargo build --release --locked
```

## Updating to a newer Minecraft version

This release intentionally targets **Minecraft 1.21.11 + Fabric** only. When moving to a newer version, update these places and push a new tag:

1. `src/injector.rs` — `TARGET_MINECRAFT_VERSION` and `TARGET_LOADER` constants.
2. `agent/src/main/resources/fabric.mod.json` — `depends.minecraft` and any `fabricloader` minimum.
3. `src/main.rs` — visible wording that mentions `Minecraft 1.21.11 Fabric`.
4. `.github/workflows/release.yml` — release notes/target wording.
5. `README.md` — this document.
6. If Fabric changes package names or the JVM attach API changes, adjust `Agent.java`'s `fabricDetected` prefixes and `agent/build.gradle.kts`'s Java/Kotlin toolchain.

The overlay code itself (`UiRenderer.kt`, `UiLayout.kt`, `ModuleCatalog.kt`) does not depend on Minecraft internals.

## Project layout

- `src/main.rs` — Rust egui launcher UI: custom title bar, window list, target panel, Inject button.
- `src/minecraft.rs` — Win32 window/process detection, version parsing, tests.
- `src/profile.rs` — OneClient and official launcher account reader, skin resolver/downloader, tiny JSON/base64 helpers.
- `src/injector.rs` — version gate, config defaults, embedded asset extraction, attach invocation.
- `agent/` — Gradle Kotlin/Java project for the overlay agent.
- `logo.png` — source key logo (also packaged as `agent/src/main/resources/logo.png`).
- `.github/workflows/release.yml` — Windows build, test, and GitHub Release pipeline.

## Scope note

There is no DLL shellcode or direct memory writing in this repository. The injected agent draws the overlay, reads/writes its own config file, and runs Aim Assist and Silent Aim through the Reflection bridge and the two bytecode hooks described above.
