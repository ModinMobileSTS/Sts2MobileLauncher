
<div align="right">
  <strong><a href="README_CN.md">🇨🇳 简体中文 (Chinese)</a></strong>
</div>

<p align="center">
  <!-- Replace with your actual app icon path or image URL -->
  <img src="doc/images/icon.png" width="128" alt="App Icon">
</p>

<h1 align="center">Slay the Spire 2 Android Launcher</h1>

<p align="center">
  An unofficial, open-source mobile compatibility layer and launcher environment for <i>Slay the Spire 2</i>, based on the Godot/Mono runtime.
</p>

<p align="center">
  <a href="https://github.com/ModinMobileSTS/Sts2MobileLauncher/blob/main/LICENSE">
    <img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License">
  </a>
  <img src="https://img.shields.io/badge/Platform-Android_7.0+-brightgreen.svg" alt="Platform">
  <img src="https://img.shields.io/badge/Godot-4.5_Mono-478CBF.svg" alt="Godot">
</p>

**Performance & diagnostics**: New profiles default to **120 FPS** on high-refresh-rate displays (60 FPS on 60 Hz displays) and enable **Settings → System → Use low-level optimizations** by default. The main menu and interactive map can drop to 24 FPS after five seconds without input and restore your FPS limit on input. An optional **Reduce combat resolution** switch (off by default) with a configurable **Combat resolution scale** ratio is available under **Settings → System** for Auto resolution landscape fights. For device diagnostics, turn on **Settings → System → Performance recording** before playing, then turn it off and open **View performance records**. Tap a JSONL recording to inspect frame peaks, slow frames and device readings in the built-in analyzer, or use the file menu to export or share it ([details](doc/build/adb-automation-debugging.md#performance-recording)). On supported kernels, cold Simplified Chinese font data can move to swap without reducing text quality. A 120 Hz display and a 120 FPS cap do not guarantee 120 presented frames/s.

**Settings → Graphics → Power optimization** is on by default. Upgrading preserves saved choices, including Off. Changes take effect on the next game launch with a compatible full pack. The same switch reduces repeated CPU work and simplifies fog, particles, lights and some screen effects. Large backgrounds, effects and Spine characters (including mods) may look softer. On supported OpenGL ES builds it skips fully transparent character transitions and empty areas inside large background layers, avoids redundant card and background passes and moves eligible Spine deformations to the GPU. Native-size OpenGL ES frames can use a direct window copy. Standard health bars and dimmed card art avoid extra rendering passes. Neutral UI tints can use ordinary image drawing. Without mods, adjacent ordinary images can share a draw call even when tilted or split into several pieces. The dual build reuses private character mesh commands as the pose moves, while updating animations and bounds every frame. Waiting to play a card does not lower the frame cap. Animation timing, FPS cap, refresh rate and rendering resolution stay unchanged. The dual build includes a modified [Spine Runtime](THIRD_PARTY_LICENSES.md); evaluation does not grant redistribution rights.

With a matching full pack, Power optimization also uses lighter shaders for recognized water, fire, attack, form and card effects. Ripples, impact flashes and Doom tints can look different. The menu stops blurring when clear, and the damage vignette stops drawing between hits. Shader compatibility is a separate setting. To compare with the original effects, turn off Power optimization and restart the game.

The updated dual-runtime APK fixes a crash when Spine animations start while previous animation callbacks are being collected. Updating the compatibility pack alone cannot replace the native extension. The matching full pack also keeps the Necrobinder and Osty flames moving with Power optimization on.

Power optimization also reduces particle density in waterfalls, sand, mist, combat bursts, character effects, events and menus. Some drifting sparks follow simpler paths. Card trails still fade out; effects tied to reward amounts, healing or completion signals keep their original controls.

In supported unmodded games, Power optimization skips repeated updates to a stationary audio listener and unnecessary parameter lookups for simple sound effects. On Android 9 or later it can also reduce silent mixing at zero media volume on the built-in speaker. With the [playback bridge](doc/build/building-and-packaging.md#fmod-16k), normal playback skips a verified zero-gain EQ band and feeds bank data directly into the decoder's input buffer. Neither mode changes sampling, buffers, voice limits or update rate.

On supported OpenGL ES builds, Power optimization skips hidden hand highlights, clips visible highlights without changing their animation, and avoids extra passes for ordinary character selection icons. It also reuses more of the Overgrowth scenery while leaving fog in motion. In the Underdocks, simplified reflections now cover two more boss encounters. Unchanged map drawings and hidden multiplayer card previews no longer need continuous redrawing in recognized unmodded scenes.

With the matching engine and pack, distant water and fog in regular Underdocks fights can update at 24 Hz at three-quarters resolution on OpenGL ES. Dense sand clouds may also look softer. This does not slow down the hand, characters or UI. In single-player, the paused room can appear still behind the map or a menu. Closing the overlay restores the live room. Stationary cards in supported grids can reuse artwork and frames; costs, descriptions and highlights stay live.

Optional [source-built Android engine and runtime](doc/build/building-and-packaging.md#native-perf): [Godot 4.5.1](https://github.com/godotengine/godot/tree/4.5.1-stable), [Swappy](https://github.com/godotengine/godot-swappy) and [Mono 9.0.7](https://github.com/dotnet/runtime/tree/v9.0.7). The GLES build submits the frame before waiting for the FPS cap, batches card cleanup in Godot on v0.115.0, and pairs with Mono to prepare frequently compiled methods during loading. Keep the matching signed template APK to roll back native libraries without deleting data.

On OpenGL ES, the matching local build prepares a shared particle program for treasure gold and related effects in v0.114.0 and v0.115.0. With GLES preparation and learning enabled, it can also prepare previously missed particle and canvas programs on the next launch. This can add startup work; [performance records](doc/build/adb-automation-debugging.md#performance-recording) distinguish compilation from loading a cached program.

On PowerVR GPUs, source-built Android engines [skip the OpenGL ES transform feedback cache](https://github.com/godotengine/godot/pull/111329) to avoid crashes when reloading particle shaders. Effects remain enabled. No need to clear game data or change the cache setting.

Source-built Android APKs include [Godot’s concurrent release fix](https://github.com/godotengine/godot/pull/118678) and protect managed resource handoffs, [unreadable packs](https://github.com/godotengine/godot/pull/113150), display recreation and controllers connecting during startup. The [updated playback bridge](doc/build/building-and-packaging.md#fmod-16k) handles interrupted reads and [missing sound banks](https://github.com/utopia-rise/fmod-gdextension/commit/a3ca50585d8ce44752adb4f05ef9b53de9ed3fde). These fixes require an APK update, not just a compatibility pack. No audio setting changes are needed.

With a matching compatibility pack, combat code preparation uses one worker or stops for the session if Android cannot start all requested threads. Gameplay still compiles code on demand. This does not rule out memory exhaustion elsewhere.

With a matching local compatibility pack and source-built runtime, performance records can also distinguish managed allocations, collection pauses and deferred native cleanup. [Compare GC settings on the same device](doc/build/adb-automation-debugging.md#gc-trials) before changing the nursery size; larger values can make an individual pause longer.

[Dual-runtime builds](doc/build/building-and-packaging.md#coreclr) default to [CoreCLR 11.0.1](https://www.nuget.org/packages/Microsoft.NETCore.App.Runtime.android-arm64/11.0.1) with [MonoMod](https://github.com/MonoMod/MonoMod/tree/e7306f4986c01e86241603cd0ecd592c57cca6d1). For compatibility, edit a launch profile under **Versions** and choose **Mono 9**. The change applies at the next game start; you don't need to reinstall, reimport game files or move saves. The APK shares one Godot engine and includes the matching [.NET Android TLS bindings](https://github.com/dotnet/runtime/tree/v11.0.1/src/native/libs/System.Security.Cryptography.Native.Android).

The dual-runtime APK keeps both runtimes offline. The first game launch after installation, upgrade or a runtime switch may take longer while the selected runtime is unpacked. Subsequent launches reuse the prepared files.

On CoreCLR, the updated APK supports the single-argument MonoMod calls used by MODs such as RitsuLib. With the matching full compatibility pack, eligible unsigned x64 IL-only MOD DLLs load from private ARM64 copies. Your installed files stay intact. This does not translate native Windows libraries.

With a matching full pack, an entry DLL or PCK whose name differs only in letter case can load without renaming the MOD. Exact names win; ambiguous matches and links are not used. Search `sts2.log` for `[ModLoad]` to distinguish registration, file loading and initialization. A successful initializer does not guarantee every feature of a MOD works.

## Screenshots

<p align="center">
  <!-- Please replace the src with actual screenshot paths -->
  <img src="doc/images/screenshot_1.jpg" width="24%" alt="Home Dashboard">
  <img src="doc/images/screenshot_2.jpg" width="24%" alt="Steam Download">
  <img src="doc/images/screenshot_3.jpg" width="24%" alt="MOD Management">
  <img src="doc/images/screenshot_4.jpg" width="24%" alt="In-game Footage">
</p>

## About the Project

This project is an experimental, unofficial Android port and launcher framework for *Slay the Spire 2*. It **DOES NOT** contain any base game files. Instead, it provides an Android shell that allows players to import and run their legally owned PC game files on mobile devices, featuring support for Mod loading, Steam Workshop browsing/direct ID or URL opening/download tracking with anonymous public browsing and WorkshopOnAndroid-compatible access fallback, local save snapshots, Steam Cloud and WebDAV save synchronization, and launcher update checks from the About page. When an update is found, the launcher can open either the GitHub release page or the Bilibili dynamic feed.

The launcher follows Android’s language setting. Traditional Chinese is shared across Taiwan, Hong Kong and Macao; this does not change the language of the imported game.

**Launch Game** turns into a progress bar while the launcher prepares the game files. Once the files pass verification, a ripple expands from the button into the game’s startup screen. With system animations disabled, the screen opens immediately.

The [startup screen](doc/runtime/compat-pack-loading-flow.md#7-godot-启动与-runtime-入口) shows the current stage, selected runtime and renderer, and elapsed time. The clock measures time on this screen, not time remaining.

In **About**, the refresh icon next to **Auto check** checks for launcher updates immediately. The icon is centered in its touch feedback area in either layout direction.

Expand **About → Contributors** to fetch the launcher and compatibility pack contributors from GitHub. Each person appears once, bot accounts are excluded, and tapping a username opens their GitHub profile.

**Installed MODs:** Search is available as soon as you open the tab. Cards fade in together when the scan finishes. Rescanning keeps the current cards in place, with edits paused until the new list is ready.

**Export installed MODs:** Expand a MOD card and tap the download icon, or long-press a card, select MODs and tap **Export**. Choose a destination in the system file picker. One MOD produces a ZIP you can import directly. For multiple MODs, extract the outer ZIP first, then import the individual ZIPs. [Which files are included](doc/modding/mod-and-compat-notes.md#mod-export)

**Steam Workshop:** Tap an author’s name to see their MODs. Press Back to return to your previous position in the browse, search or subscription list. Reopening a public list within five minutes can reuse its first page. Older lists (up to 24 hours) are marked as saved while refreshing. Starting or stopping a download updates its button in place without shifting neighboring cards or taking focus from them. Required MODs are checked against Steam and the current local installation. An incomplete check can be retried. **Compatible Workshop access** chooses between Steam and a relay based on the current network, not your language. If a route stalls or returns an error page instead of item details, update checks and downloads can retry on the other route. Turn it off for Steam-only access. This does not change the MOD download source. UGC defaults to six parallel chunks on unmetered connections and two on metered connections; manual settings take precedence. [Workshop settings](doc/modding/mod-and-compat-notes.md)

**Installed Workshop MODs:** Updates keep their original source and branch. To switch, choose **Download again from…** on the item page or tap its status in **Downloads**. Choose Steam or, if enabled, Spire Supply Station. You do not need to uninstall the MOD. **Version unknown** means the installed version cannot be compared yet. **Steam check failed** refers to the update lookup, not the download. If a download fails, report the Workshop ID, stage and error shown, never a signed link or account credentials.

**Steam multiplayer (Android arm64, off by default):** Launcher v0.1.16 and [compatibility pack v0.8.2](doc/build/building-and-packaging.md#bionic-steam) support both local and Steam play. Select a launch profile and turn on **Settings → System → Original Steam multiplayer**. If components are missing or damaged, confirm the download from [GameNative](https://github.com/utkarshdalal/GameNative) or cancel and import `steam-androidarm64-20260709.tzst` locally. Sign in to Steam Center with an account that owns the game and authorize it for this profile. Restart the game to publish its Steam online/game activity, host or join a friend's lobby, and accept Steam lobby invitations while the game is running. The Android build has no desktop Steam overlay; an invite uses the game's original join flow. Turn the switch off and restart to restore local play. Other profiles keep their own settings. No Steam client files are bundled. The native client shares the game process with MODs: use trusted files only and back up saves. See [requirements and diagnostics](doc/runtime/compat-pack-loading-flow.md#bionic-steam).

**Versions → Compatibility Packs → Online Updates** checks the project's [official compatibility releases](https://github.com/ModinMobileSTS/sts2-android-compat/releases) and lists signed versions you can install without updating the APK. When no installed full pack matches your game, the launch prompt can offer to download a verified official pack and continue. Checks never install updates on their own, and an older copy bundled with the APK cannot silently replace a newer installed pack. Online updates require a trusted release key in the APK and a signed release; local packs, ZIP import and the offline fallback still work without them.

[Compatibility pack v0.8.5](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.5) fixes incorrect plural forms in card and relic text on CoreCLR and uncovered edges on Ancient event backgrounds at low Game Scale. If the device cannot start both combat warmup threads, the game now uses one or skips warmup. Exit the game, refresh **Online Updates**, install the pack and relaunch. No APK reinstall or game reimport is needed.

**The core architecture consists of three layers:**
1. **Android Launcher Shell (`android/`):** Handles game data importing, Steam login and game downloading, Steam Workshop public browsing, direct ID/URL opening, and download tracking with optional compatible access for public Community pages and API requests, local save snapshots, Steam Cloud/WebDAV save syncing, and local file/MOD management. Once everything is ready, it boots up the Godot game process.
The launcher utility pages use a compact dark Material 3 shell, including toolbars, dialogs, and bottom sheets. File Browser provides clickable breadcrumbs, a clipboard banner, name/time/size sorting, add/import actions, and readable contextual multi-select controls. Logs provides source/date filtering and a **Package latest** action that shares the newest live `godot.log` and `sts2.log`, excluding archives. File multi-selection offers share/export; the line-numbered viewer switches between whole-file actions and copy/share/expand-range actions, with working wrap/horizontal-scroll modes, in-file search, and smooth pinch-to-resize text. The Workshop page is unchanged by this UI update.
You can **Package latest** while the log list is still scanning. The launcher checks global and profile logs first and uses the newest live files found so far. Long-press a log to select it, then tap **Select all** to include new results that match the current filter. Changing the selection manually stops this automatic selection. Share and export use the selection at the time you tap the action.
After an unexpected exit, reopen the launcher and use **Logs → Package latest** before starting another game. On Android 11+ this also includes the most recent exit report from the last 24 hours if available. **Crash reports** keeps up to five reports from the past week. They include the exit reason, device and launch settings, memory statistics and available stack frames ([native traces on Android 12+](https://developer.android.com/ndk/guides/debug#debug-tombstones)). Android can discard traces. Reports stay local until you choose to share them or use the log assistant. Turning logging off disables collection.
If startup stops before the game loop begins, **Package latest** and the latest crash banner also include the matching section of `android-launch.log` when available. It shows when engine setup, game pack mounting and project settings loading began and how long completed steps took. A start without a finish marks the last known step, not necessarily the cause. Manual selection shares only the files you choose.

**Frozen game, no crash?** With logging on, a focused game that stops producing frames for 10 seconds (30 during detected loading) saves a local `hang-*.log` in **Logs**. This does not close or restart the game. If frames resume, the report notes recovery. It contains available thread CPU and Java stack samples, launch settings and recent scene/MOD identifiers when present. A MOD's last message is not proof of fault. **Package latest** also includes the latest such report from the current or last game launch within 24 hours. After another game launch, select older reports manually.

If Android recorded an **App not responding (ANR)** exit, the next launch offers the latest report once, before automatic game startup. Tap **Export logs** to save a ZIP or the share icon to send it. The ZIP contains just that report and its matching startup log section if available. **Back to launcher** skips automatic game startup this time. Android may not retain thread stacks; the remaining report is still exportable.
2. **Android Compatibility Pack (`port-mod/` submodule):** Acts as a low-level hook (based on Harmony), loaded at the very beginning of the game boot process. It intercepts and fixes various PC-to-Android incompatibilities (e.g., input adaptation, path redirection, PC-specific shader replacement, Mod loader bridging).
3. **Base Game (Provided by User):** Supplied by the user either by importing the PC version's `SlayTheSpire2.zip` or another supported archive (including RAR/RAR5, 7z, tar/tgz/tbz/txz, gzip, bzip2, xz, zstd, lz4, cab, cpio, ar, and lha), or by legally downloading it via the SteamPipe API after logging into their Steam account within the app.

**Game startup:** Live app logs scroll up behind the loading indicator and fade toward the top. The background stays black when logging is off. A pause in the log does not necessarily mean the game has stalled.

**Settings → System → Manage storage:** Compare game versions, imported and Workshop mods, saves, snapshots and other private files across all profiles. Totals include app cache but not the APK. Tap a category or explore the space map to find large folders and select an item in File Browser. Cleanup offers the Workshop listing cache, old shared copies and preview files; archived logs require a separate opt-in. Use Mods or the version manager to uninstall content safely.

**Other files → tmp** is shared by the launcher, game runtime and mods. On a fresh start, the launcher automatically removes old `MonoMod_DMD_<32 hex digits>.dll` files from this folder. These are temporary patch assemblies, not a JIT cache. Files created during the current session and other temporary files are left alone.

**File Browser → Text Editor:** Tap a UTF-8 file (up to 4 MiB) to edit it locally with [Sora Editor](https://github.com/Rosemoe/sora-editor/tree/0.23.7). The editor highlights saves, JSON, YAML, configuration files, markup and common scripts. Tap the syntax label to switch modes or the line/column indicator to jump. Use the scrollable symbol row, undo/redo and find/replace without leaving the file. Wrap and read-only controls are under **More**. Save before opening the file in another app.

**Password-protected ZIPs:** When you pick a game, MOD, compatibility pack, save or full backup locally, the launcher prompts only if the ZIP is encrypted (ZipCrypto or AES). You can retry without picking the file again or cancel without replacing your saves. Passwords are not saved.

**Game ZIP extraction errors:** If an entry fails to decompress, the launcher stops without restarting extraction or replacing your installed game. For errors such as `invalid stored block lengths`, test the ZIP on your PC, then copy it again or create a fresh ZIP from the game folder.

Open **Log Assistant** from the log list toolbar or **LLM analysis** in a file’s menu. Configure an OpenAI-compatible Chat Completions provider with tool calling, then ask “Why did the game crash on its last launch?” The assistant can find current and rotated app logs, search for a literal keyword and read the surrounding lines while the game keeps writing. There is no file picker or per-question approval. Only your question, conversation and requested evidence go to the provider; connection settings are encrypted locally. Answers stream into the chat and are rendered with [Markwon](https://github.com/noties/Markwon). See [tool behavior and scope](doc/architecture/project-structure.md#31-日志分析模块).

**Interrupted Steam download?** Open Steam Center and choose **Resume download** under the saved version. The launcher checks local files and downloads only missing or damaged chunks. To stop deliberately, use **Stop and keep progress**. Resuming requires Steam authorization for the original version.

The Steam game-download page's **Custom** card supports either a branch name or an exact **ManifestID**. Manifest mode can read the current manifests of visible Steam branches or accept a manually entered ManifestID for the Windows depot (`2868841`); the list is not a historical catalog. Downloads still require an account that owns the game and Steam authorization. Unavailable snapshots do not fall back to another version, and downloading an older build does not guarantee Android compatibility. Use an isolated launch profile for old saves/MODs. See the [Steam download flow](doc/plan/steam/steam-login-download-cloud-plan.md#92-ui-入口).

If Steam cannot read the saved sign-in, unlock the device and retry. **Go to Account** opens the recovery options without clearing anything. If this persists after a reinstall or backup restore, confirm **Reset local Steam login data** and sign in again. Saves, installed game files and MODs are kept.

In **Settings → Saves**, open **Compare saves and review pending syncs**. Choose Steam Cloud and/or WebDAV for a read-only comparison with local slots, including active runs, progress and recorded versions. Retry failed operations separately. Only an unchanged, full-auto clean-exit upload interrupted before writing is eligible for one automatic retry when the launcher is online. Steam uses its own authorized file servers, not Workshop compatibility relays. **Snapshot timeline** lets you preview and check a restore, favorite manual saves and lock important snapshots outside the rolling limit.

When saves conflict, compare progress and timestamps first. Open **Conflict details** for file names and the full slot comparison. Confirming which copy to keep applies to all supported slots in the current profile. If Steam reports a duplicate upload, the launcher checks the cloud copy and leaves the upload pending if it cannot confirm a match.

If you finish a previously synced run on this device, a regular Steam Cloud or WebDAV pull skips its unchanged save and backup when the same slot’s local history confirms the result. This keeps the cloud copies intact. New or changed cloud saves still follow the normal sync rules, and explicitly choosing the cloud copy in a conflict still restores it.

Steam Cloud and WebDAV keep normal saves (`profile1–3/saves`) and MOD saves (`modded/profile1–3/saves`) separate, including their `profile.save` selectors. A PC UI-only or quick-restart MOD may still select the MOD save directory; syncing does not merge it into normal saves. On a MOD-free phone, back up both save sets, then explicitly use **Extra Settings → MOD Save Transfer → MOD Save → Normal Save** if appropriate. This overwrites destination slots and cannot convert MOD-specific content. See [save path mapping](doc/plan/steam/steam-login-download-cloud-plan.md#102-本地路径映射).

For a **new built-in LAN lobby**, the host chooses a limit of **2–7 players including the host** in the game settings. The original lobby protocol cannot encode an eighth player. Older settings above seven take effect as seven; clients do not need to change their settings. Daily runs and lobbies created with the custom limit disabled keep the original four-player limit. This setting does not control Steam or external lobby MODs.

Five to seven players remain experimental. The full compatibility pack expands treasure relic holders and rest-site character slots, including safe fifth-player focus and distinct treasure award/fight hand placement. This fixes the five-player chest flow that previously stopped after rock-paper-scissors, but other screens may still assume four players.
On Android, the full compatibility pack restores the multiplayer reaction button that is missing from the imported PC scene. It remains available after entering a multiplayer lobby, including the character/ready screen and visible wait overlays, not only after the run has started. Touch and drag from the floating button to choose one of the original reaction-wheel wedges, then release to send it through the payload's existing reaction synchronizer. The wheel is centered on the button in viewport coordinates, and its selection animation keeps a stable neutral position for every wedge after responsive Canvas/UI resizing, so pointing around a full circle no longer shifts the wheel toward the lower-right. On release, the viewport center is converted back to the reaction container's control space before the original local animation and network normalization run, keeping the sent reaction visible under scaled Canvas layouts. The Extra Settings → System switch `Show multiplayer emoji button` controls the button at runtime and defaults to enabled.
The in-game Quick panel, mouse and keyboard shortcuts stay visible when dragged away from their starting positions. The Quick panel button snaps to the nearest side on release; the mouse and keyboard buttons remember where you leave them.

The Extra Settings → Input switch **Use built-in full keyboard** (off by default) opens a PC-style keyboard in the game. For shortcuts bound by the game or a MOD, hold Shift, Ctrl, Alt or Win with one finger and tap the other key with another. You can also tap a modifier once for the next key, or hold it until it turns dark and lift your finger to keep it locked. For example, lock Alt and tap `1` through `5` for `Alt+1` through `Alt+5`. Tap Alt again to unlock. Caps Lock toggles independently.

Esc and F1–F12 are always visible; the direction keys send normal arrow-key events. Use the switcher above the keyboard to return to the system keyboard. Switching keyboards, hiding the panel or leaving the game clears the modifiers.

Bluetooth/USB keyboards and mice use Godot's existing physical-input path. With the current APK and **full compatibility pack**, an actual hardware key press, mouse click/wheel or deliberate mouse movement switches touch-only card previews, reward/shop confirmation and tooltip restrictions back to PC behavior; the next finger press restores the saved touch settings. Connecting a device alone does not switch modes. An active pointer gesture keeps its original rules through release; input from a competing pointer is ignored until that competing stream ends. The built-in keyboard, system IME and floating touch-mouse button do not masquerade as hardware. Physical Escape keeps the game's normal rebindable key-down/key-up path. With the updated full pack, one Android Back gesture or button press cancels or pauses once, and two quick presses still work separately. No extra setting or key mapping is added, and offline bootstrap does not provide these interaction patches. See [input and compatibility loading](doc/runtime/compat-pack-loading-flow.md).

With the full compatibility pack, swipe up or down on the main menu buttons to reach entries that extend off-screen. Tap to select. No MOD is required; if a MOD such as RitsuLib provides a scrolling menu, it keeps its own layout and scrolling behavior.

In automatic mode, a full pack with the gamepad fix lets you play cards and choose card rewards with the game's normal controller bindings. You don't need to tap the screen to confirm. Finger taps still use your saved preview and confirmation settings.

Launcher `v0.1.16-fix` and full compatibility pack `v0.8.4` fix LT and RT (L2/R2) in both automatic and PC modes, including on controllers that report buttons instead of analog triggers. The game uses your current bindings; by default, release LT to view the draw pile or RT to view the discard pile.

If the game prompts for A when you need to press B, connect the controller and turn on **Settings → Controls → Peripherals → Swap gamepad A/B and X/Y** for that device. Launch the game again. This swap is off by default, works in both automatic and PC modes, and does not change system controls or game bindings.

Under **Peripherals** at the bottom of **Settings → Controls**, turn on **Peripheral controls (PC mode)** to keep the original keyboard, mouse and gamepad behavior from the next game launch, even after a touch. Touch previews, extra confirmations, mobile hand and tooltip changes, the floating reaction button and finger scrolling are suspended. The launcher also pauses the built-in keyboard, floating mouse/keyboard and automatic keyboard requests. You can still open the system keyboard manually. Turn the switch off and relaunch to restore your saved touch preferences and automatic switching. The in-game changes require the full compatibility pack v0.8.2 or later, not the offline fallback.

The full compatibility pack also supplies the game's locale-font fallback to Godot popup windows, including `OptionButton` dropdown items and separators. Some Samsung firmware does not reliably select CJK fonts for these separate popup windows; the fix preserves their existing fonts and does not bundle duplicate game fonts.

**Settings → System → Use low-level optimizations** is on by default, including upgrades. Tap the arrow to configure OpenGL ES shader precompilation, combat effect caching, background combat code compilation and learning from cache misses. Restart the game after changes. The first shader pass scans the game's non-debug scene, material and shader directories, not MOD directories; later launches reuse matching disk caches. **Cache common combat effects** keeps a small set of frequently used scenes in memory. Encounter-specific effects and monster visuals can leave the cache when the room changes.

With the updated full pack on Vulkan, **Cache common combat effects** prepares hit and block particles during startup instead of waiting for the first attack. The first launch can take longer. This setting is independent of power saving.

With an updated pack, CoreCLR and the paired Mono runtime warm up the first turn, your deck and newly drawn cards. Each runtime learns its own missed methods for future launches. Startup and fully covered solo combat transitions may last a little longer so background compilation can finish before play. No card plays are simulated. See [warmup and limits](doc/runtime/compat-pack-loading-flow.md#performance-preloading).

On supported builds, low-level optimizations also reduce temporary allocations when refreshing the hand and querying combat effects. MODs still see each playability check and can change the roster, card visibility and effect order between queries.

If drawing or playing cards stutters with RitsuLib 0.6.27, install [compatibility pack v0.8.3](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.3) or later under **Versions → Compatibility Packs → Online Updates**. Keep **Use low-level optimizations** on and restart the game. The fix detects redundant scans rather than checking the RitsuLib version. No APK reinstall, MOD downgrade or save changes are needed.

Updated source-built Android runtimes reuse repeated short text shaping and font searches without slowing down overlay refreshes. When different packs use the same material UID, a verified explicit dependency can still select its own material. With the matching full pack, GLES startup preparation skips external inputs, not actual MOD rendering. Eligible first-turn MOD callbacks can be compiled in advance without executing them.

On supported solo game versions, low-level optimizations prepare card displays during transitions and on the rewards list, and spread deck selection work across frames. Selection, confirmation, cancellation and rerolls stay with the game.

The older **Preload** controls are disabled, not erased. Turn off low-level optimizations to restore them, including the optional experimental native render-replica warmup. Use the matching full compatibility pack (`v0.8.2` or later) and engine; Vulkan does not use the OpenGL ES cache. See [warmup boundaries and diagnostics](doc/runtime/compat-pack-loading-flow.md#performance-preloading).

On Vulkan, source-built Android engines [try another descriptor pool](https://github.com/godotengine/godot/pull/114313) when the driver reports a fragmented or exhausted pool during combat. They skip that pool until a set is freed or the pool is successfully reset ([thanks to @bigxinyuan222](https://github.com/ModinMobileSTS/Sts2MobileLauncher/pull/188)). This does not change the renderer or recover from device memory exhaustion.

With low-level optimizations on, single-player transitions use a small extra loading window for the current deck, orbs, combat UI, encounter and potential summons. The selected encounter takes priority over the rest of the act for background compilation. The combat effect option also prepares isolated poses and effects behind the transition without triggering attacks or audio. The menu and compendium templates stay cached; the results screen prepares additional menu assets. On supported builds, compendium lists fill over multiple frames, and single-player combat reuses orb visuals and batches hand layout. Loading screens can last slightly longer. Chinese glyph warmup includes compendium text.

The full pack also prepares ordinary MOD characters, cards and encounters during single-player loading. Declared character assets stay for the run; monster scenes and backgrounds are room-local. MOD directories are excluded from permanent miss learning. The paired engine prepares already loaded MOD shaders and a limited number of methods for selected models, not whole MOD libraries. If a MOD replaces a UI method, the corresponding optimization backs off. Playability checks still run on every request with MODs enabled.

With the paired engine, background compilation prioritizes learned misses, combat and results screens, then adapts to the selected character and room. It does not compile the entire card and monster catalogue. The custom Android engine generates supported noise textures in the background and batches long OpenGL ES particle initialization, including the insufficient-energy bubble. A texture can appear after its scene, and initial particle positions may differ slightly. Normal animation playback is unchanged.

[Performance recordings](doc/build/adb-automation-debugging.md#performance-recording) keep the same five measurements for normal frames. Schema 2 also records per-frame transition-mask evidence, compressed state runs, active room/screen/action, combat side/turn/action flags, and the previous frame state needed to distinguish black loading/transition time from visible gameplay. With an updated compatibility pack, the recorder also recognizes the character transition left in place after entering a run. Frames longer than 16.67 ms also report the current activity, measured phases, swap and inter-frame waits, and time not covered by probes. The custom engine reports particle preprocessing, shader compilation, texture uploads, scene creation and text shaping; the paired Mono runtime adds render-thread JIT and GC pauses. These are render-thread timings, not GPU completion times.

Open a recording in the analyzer’s **Device** tab to see estimated whole-device power and energy use, including the screen and other apps. The analyzer infers the current unit (µA or mA) and discharge sign from the recording, including older files. Record unplugged and check coverage before comparing runs. If readings are missing or inconsistent, the analyzer explains why it cannot estimate power.

---

## Legal Disclaimer

- **Unofficial Project:** This is an open-source technical research project created by the player community. It is not affiliated with Mega Crit, *Slay the Spire 2*, or the Godot Engine, nor does it represent their views.
- **No Game Assets Provided:** This repository **ABSOLUTELY DOES NOT** contain or distribute any copyrighted commercial game assets (including but not limited to audio, images, PCK files, core logic DLLs, etc.).
- **Legal Use:** Please comply with relevant software licenses, platform rules, and local laws. You must **legally own** a PC copy of *Slay the Spire 2* to use this tool to run the game on your own device.
- **No Pirated APK Distribution:** Do not use standalone APKs bundled with commercial game assets for public release or commercial monetization.

---

## Credits & References

The creation of this project relies heavily on the explorations of the open-source community. Special thanks to the following projects for their inspiration and code references:

- **[StS2-Launcher_Mod_Manager](https://github.com/iunius612/StS2-Launcher_Mod_Manager)**
  Provided underlying concepts for stripping the Godot/Mono runtime, Android compatibility patch load orders, and design references for some build scripts.
- **[SlayTheAmethystModded](https://github.com/ModinMobileSTS/SlayTheAmethystModded)**
  An unofficial mobile launcher for STS1. The reverse-engineered integration and source code for `steam-protocol`, `steam-content` (SteamPipe game downloads), and Steam Cloud saves in this project are primarily ported/adapted from it.
  The default-off **Settings → Controls → Floating mouse button** also follows its draggable circular mouse-button design, with independently implemented input handling and artwork. Tap once to arm one right-click; tap again before touching the game to lock right-click mode; tap again to unlock. See [runtime controls](doc/runtime/compat-pack-loading-flow.md).
- **[steamclient-android](https://github.com/mvscottdev/steamclient-android)** (MIT) and **[GameNative](https://github.com/utkarshdalal/GameNative)**
  References for the optional Bionic Steam client bootstrap and component packaging. The multiplayer bridge targets the game's Steamworks.NET manual dispatch and SteamNetworkingSockets, not the reference project's legacy P2P implementation.
- **[WorkshopAndroidDownloader](https://github.com/Apricityx/WorkshopAndroidDownloader)**
  Android Steam Workshop downloader reference used for the launcher Workshop browsing, download, and update-tracking flow.
- **[SteamTracking/Protobufs](https://github.com/SteamTracking/Protobufs)** (The Unlicense): reference for Workshop child IDs and counts in Steam’s published file messages.
- **[Spire Supply Station / 尖塔补给站](https://workshop.apricityx.top), by apricityx**
  Optional anonymous Workshop download service. Enable **Download with Spire Supply Station** in Workshop settings (off by default); the About icon beside the switch provides acknowledgements, copyright information and external links. The native downloader does not send Steam login credentials to the service. **Download branch** applies to both sources; the station can only download branches it can match for the item. See [Workshop download notes](doc/modding/mod-and-compat-notes.md#41-可选的尖塔补给站下载) and the [service terms](https://workshop.apricityx.top/legal/terms).
- **[STS2-RitsuLib](https://github.com/BAKAOLC/STS2-RitsuLib) / [BaseLib-StS2](https://github.com/Alchyr/BaseLib-StS2)**
  Served as vital test baseline reference libraries for troubleshooting Android MOD compatibility.
  The native [BaseLib save regression](doc/modding/offline-mod-validation.md#33-baselib-扩展存档原生回归) uses a locally supplied BaseLib DLL and original game references; neither is redistributed by the test project.
- **[Sora Editor](https://github.com/Rosemoe/sora-editor/tree/0.23.7)**
  The Android editor core provides the text buffer, line numbers, editing, undo and search. Its LGPL notice is available in **File details → Sora Editor**.
- **[Google Material Symbols](https://fonts.google.com/icons)**
  Provides the official rounded icon outlines used by the launcher UI, generated into Android vector drawables from the bundled font.
- **[Android desugar_jdk_libs](https://github.com/google/desugar_jdk_libs)**
  Provides Java 8+ library API compatibility (including `java.time`) for Android 7.x devices.
- **[libarchive-android / libarchive](https://github.com/zhanghai/libarchive-android)**
  Reads non-ZIP archives for local game and MOD imports. Encrypted non-ZIP entries, links and special files are rejected.
- **[ZXing Core](https://github.com/zxing/zxing/tree/zxing-3.5.3/core)**
  Renders the Steam sign-in QR code on your device. The Steam authentication flow references [SteamTracking](https://github.com/SteamTracking/Protobufs), [SteamKit](https://github.com/SteamRE/SteamKit) and [steam-session](https://github.com/DoctorMcKay/node-steam-session).
- **[Zip4j](https://github.com/srikanth-lingala/zip4j)**
  Detects encrypted ZIP entries and reads ZipCrypto and AES data for local imports. It does not change background downloads or signed updates.
- **[Godot Engine / Godot.NET.Sdk](https://github.com/godotengine/godot)**
  Provides the engine and Android template. The test-only Godot.NET.Sdk 4.5.1 harness also exercises native resource preparation and shader lifecycle behavior using synthetic scenes, without commercial game data or additional APK dependencies.
- **[libpng](https://www.libpng.org/), [libwebp](https://developers.google.com/speed/webp) and [OpenSSL](https://openssl-library.org/)**
  The optional desktop graphics regressions use these libraries to check local texture samples and [Cairo](https://www.cairographics.org/) to compare text pixels. They add no APK dependency.
- **[Spine Runtimes / spine-godot](https://github.com/EsotericSoftware/spine-runtimes/tree/4.2/spine-godot)**
  Combat animation warmup constructs a fresh native Spine sprite instead of duplicating and stripping its mesh children. The [native regression](doc/runtime/compat-pack-loading-flow.md) uses an independently supplied official extension and synthetic artwork; it adds no APK dependency. Spine's own runtime/editor licensing applies, not MIT.
- **[.NET / Mono](https://github.com/dotnet/runtime) / [Ekyso StS2-Launcher](https://github.com/Ekyso/StS2-Launcher)**
  The existing custom Android Mono runtime is retained. An **opt-in experimental memory-total repair** changes one SHA-pinned ARM64 instruction, without changing heap limits or the MOD itself. It is not a source rebuild or a complete Android memory-accounting fix; the native library remains unchanged by default. See [scope, test builds and rollback](doc/build/building-and-packaging.md#41-实验性-mono-内存总量修复默认关闭).
- **[Ekyso Harmony / MonoMod](https://github.com/Ekyso/Harmony)**
  Mods compiled against the desktop all-in-one Harmony can now resolve public MonoMod and Cecil types such as `ILContext`, `ILCursor` and `ParameterDefinition` through `0Harmony`. This does not replace the Android hook backend or guarantee every mod's patches work.
  Runtime staging now removes a legacy native-layout write from the SHA-pinned `MonoMod.Utils.dll`, retaining its managed assembly-resolution cache. The repair is restricted to the verified custom Mono pair and does not modify game or MOD assemblies. Same-version APK upgrades also refresh stale published copies. See [safety scope and verification](doc/build/building-and-packaging.md#42-monomod-原生布局安全修复默认启用).

*(For detailed third-party open-source licenses, including test-only Kotlin Test/JUnit, [Robolectric](https://github.com/robolectric/robolectric) (launcher data-safety regressions), and OkHttp MockWebServer dependencies that are not packaged into the APK, please see [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md))*

---

## Core Security Notes

For the safety of your device and accounts, please pay strict attention to the following when using and compiling this app:

1. **ADB & `Debuggable` Risks:**
   The current default release build configuration **keeps `debuggable=true`** (to facilitate log capture in case of crashes). This means any computer or malicious software connected to your phone with `ADB` permissions can extract data from this app (including encrypted Steam credentials). **NEVER grant ADB debugging permissions to untrusted computers or third-party app stores.**
2. **Steam Account Security:**
   - This app will **NEVER** upload your Steam account password to any third-party server. The password and the Steam Guard code entered for the current login remain in memory only; they are not written to disk, an Android service intent, or logs.
   - Choose **Sign in with password** (account name, not your nickname) or scan the on-screen QR code using Steam Guard on **another device**. Never share that code or approve an unfamiliar device or location. If the notification does not arrive, choose another verification method when Steam offers one. Switching methods keeps the original countdown.
   - A pending request, including the current QR challenge when applicable, is encrypted locally for up to four minutes. If the original response is lost, the launcher does not automatically resubmit your password or one-time code.
   - A saved login does not guarantee connectivity. **Verify token** in Steam Center or Workshop checks with Steam. A network failure does not sign you out. To report a problem, use **Copy sign-in diagnostics** instead of sending account details or screenshots of your QR code.
   - The `Refresh Token` is encrypted and stored locally via Android's `EncryptedSharedPreferences`.
   - For Steam mobile confirmation, polling starts immediately. You can switch to the Steam app, approve the request, and return normally; keeping this launcher in a floating window or split screen is not required. A foreground authentication service keeps the transaction alive and reconnects to Steam CM when possible, while cancel or expiry removes the pending transaction.
   - **Strongly Recommended:** Only log into Steam using an APK compiled by yourself from trusted source code or obtained from a highly trusted channel.
3. **Malicious MOD Risks:**
   Mods for *Slay the Spire 2* are essentially arbitrarily executed C# code. **Malicious Mods can bypass the sandbox to directly read local files on your phone (including configurations containing your Steam Token).** Before attempting to install unknown Mods from untrusted sources, **make sure to log out of Steam in the app settings** to prevent account theft.

---

## How to Build (APK Packaging)

> **Note:** For complete environment configuration and parameter details, please refer to [`doc/build/building-and-packaging.md`](doc/build/building-and-packaging.md).

### 1. Prerequisites
- **OS:** Linux / macOS / WSL (Windows)
- **Toolchain:** 
  - JDK 17+
  - Android SDK (API 35) & NDK
  - .NET SDK (for compiling C# compat plugins)
  - Python 3

### 2. Get the Source Code
Because it includes the compatibility pack submodule, please clone with the `--recursive` flag:
```bash
git clone --recursive https://github.com/ModinMobileSTS/Sts2MobileLauncher.git
cd Sts2MobileLauncher
```

### 3. Local Environment Setup
Copy the environment variable templates and modify the `.env` and `local.properties` files according to your actual local paths:
```bash
cp .env.example .env
cp local.properties.example local.properties
```
> **Note:** The `.env` file must configure `JAVA_HOME`, `ANDROID_HOME`, `DOTNET_BIN`, and the original PC DLL reference paths used for compiling the compatibility pack (`STS2_ORIGINAL_*_REFERENCE_DIR`).

### 4. Sync Runtimes and Dependencies
After preparing the local reference inputs, run the following script to stage the runtime artifacts into git-ignored directories:
```bash
tools/android/sync-runtime-from-references.sh
```
The pinned Android FMOD 2.03.06 libraries and `fmod-release.aar` come from Utopia-rise's [prebuilt 6.1.0-4.5.0 addon](https://github.com/utopia-rise/fmod-gdextension/releases/download/6.1.0-4.5.0/addons.zip). See [FMOD Android build inputs](doc/build/building-and-packaging.md#44-fmod-android-构建输入) for the debug/release layout, checksums, and why the APK cannot be used as the reference input.

For a **16 KiB** build, [rebuild the ARM64 playback bridge](doc/build/building-and-packaging.md#fmod-16k) using the pinned Godot extension, godot-cpp and [FMOD's 2.03.06 C/C++ headers](https://github.com/fmod/fmod-for-unreal/tree/716995c9b06c664871de311141af8658661ee9b8/FMODStudio/Source/FMODStudio/Public/FMOD). Dual builds prefer the prepared bridge unless a library directory is explicitly selected. Both FMOD engine libraries stay unchanged. The upstream bridge still requires 4 KiB compatibility. Workshop links zstd statically in either build.

### 5. Stage Compatibility Packs (Compat Packs)
Stage both bundled compatibility artifacts into APK assets:
```bash
tools/android/stage-bundled-compat-artifacts.sh
```
Release builds verify and embed the original schema-2 ZIP from the [official v0.8.5 release](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.5) (revision 805, 12 targets, CoreCLR and Mono), plus the separately built `offline-bootstrap/` fallback pack. The bundled pack is available offline on first install and recognized by its exact ZIP hash in the online list. The published `v0.1.16-fix` APK bundles `v0.8.4` and `v0.1.16` bundles `v0.8.2`. Both can install `v0.8.5` online. The full LT/RT fix still requires the `v0.1.16-fix` APK or later.

See the [release SOP](doc/build/building-and-packaging.md#6-构建内置兼容包) for choosing between an OTA-only compatibility release, a new APK with a pinned official release, and a local development build. Signing and build-time verification use [Python `cryptography`](https://github.com/pyca/cryptography); only publishing requires the Ed25519 private key. The APK bundler trusts the same public key as the launcher.

The signed pack and local matrix both include **v0.115.0 public-beta** ([Steam build `27301894`](https://steamdb.info/patchnotes/27301894/)) as a separate target, compiled against the original v0.115.0 DLL, while retaining the older targets.

The **v0.111.1 stable/public** target is separate from the retained **v0.111.0 beta/public-beta** target. Its original `sts2.dll` SHA-256 is `3fb1fa1bf0249087b706a5d0f062a60579e2f5b08df4ee477ddd6f2607f654d5`. Both reuse `original-v0.111.0`, the existing v0.111.0 `STS2_ORIGINAL_V1110_*` references and `STS2_TARGET_1110`; there is no new flavor or V1111 variable. The managed API/runtime IL and dependencies are equivalent, but separate target metadata keeps Workshop's `auto` branch fallback correct for archive imports: v0.111.1 uses `public`, while v0.111.0 keeps `public-beta`. This does not override a branch recorded by a Steam payload download. Desktop audit and native/headless ModelDb initialization are not Android UI/gameplay, ordinary MOD or LAN certification, and do not establish v0.111.0/v0.111.1 cross-version LAN support. For an optimized v0.111.1 body ZIP, use the matching v0.111.1 original ZIP and `s201111` project in the [body export example](doc/build/building-and-packaging.md#11-生成-android-优化本体-zip可选).

The retained `v0.113.x` public-beta variant supports **v0.113.0 and v0.113.1** under the stable target id `v0.113.0`, with both exact DLL hashes. It retains the v113 game-mode, merchant, treasure-layout and atlas-aware blur adaptations and the payload-owned transport handshake introduced in v0.111.0. v0.113.1 changes gameplay, saves and tooltip APIs without changing the contracts used by this variant; shared Android compatibility does not imply ordinary MOD API equivalence or cross-version LAN support. The historical `original-v0.113.0` / V1130 compile gate uses v0.113.1 references. The older `v0.111.0` target remains available. The `v0.110.x` line keeps its shared target id for v0.110.0/v0.110.1; v0.109.0/v0.109.1 similarly share `v0.109.0`. A target may declare `sts2_dll_sha256` as a legacy string or a list of supported hashes.

The offline bootstrap is only auto-matched when no installed full pack matches the imported payload's SHA/version. Its wildcard is a best-effort fallback, not a compatibility guarantee: probe v2 accepts only understood runtime API shapes, marks success after real ModelDb initialization, and prevents a known-failed pack/version/payload-SHA tuple from being auto-selected again. Run `offline-bootstrap/tools/test-offline-contract.sh` to validate synthetic API changes and every locally configured original reference.

If the current launch profile has no usable compatibility pack, launching now opens a recommendation bottom sheet instead of only showing an error. It first recommends the best matching bundled or installed full target; only when no full target matches does it offer the generic offline fallback. The profile is changed only after the user chooses **Use recommendation and continue**, and the sheet can instead open compatibility pack management directly.

To rebuild the full family from unpublished changes in your local `port-mod` checkout, explicitly select `matrix`:
```bash
COMPAT_PACK_BUILD_MODE=matrix tools/android/stage-bundled-compat-packs.sh
```
Legacy per-version branch packs remain available for diagnostics:
```bash
COMPAT_PACK_BUILD_MODE=legacy tools/android/stage-bundled-compat-packs.sh
```

When bringing up a new game version, run the source-level port compatibility audit before editing targets or patches:
```bash
tools/port_mod_ast_audit.py \
  --old-source ../s2_original/s201101 \
  --new-source ../s2_original/s201110 \
  --port-mod port-mod/STS2AndroidPortCompat \
  --out .agent/reports/v111-port-mod-ast-audit
```
See [`doc/build/building-and-packaging.md`](doc/build/building-and-packaging.md) for report details and status meanings.

### 6. Build the Importer APK

The default build and both private test packages remain **ARM64**. An optional [experimental x86_64 importer](doc/build/building-and-packaging.md#x86-64) is built separately for GitHub Releases only. It does not support native Steam multiplayer. This does not disable the launcher's Steam downloads, cloud saves or LAN mode. It requires a licensed FMOD Engine Android 2.03.06 SDK and the separate [Android x64 runtime packs](THIRD_PARTY_LICENSES.md).
Run the build script. This will output an "Importer APK" that **DOES NOT** contain the base game (the recommended, legally compliant distribution method):
```bash
tools/package/build_importer_apk.sh
```
The importer uses the signed, pinned official compatibility ZIP unless you opt into `COMPAT_PACK_BUILD_MODE=matrix` to test local compatibility changes.
Upon successful build, the APK is output to `dist/sts2-re-importer.apk`. Release
builds explicitly enable **v1/v2/v3** and disable v4; no `.idsig` is produced or
required. Packaging verifies all three and, if a previous stable APK exists,
refuses to replace it with a different signing certificate. Keep the **original
keystore and certificate** for in-place updates, even if earlier releases used a
debug certificate; generating another debug keystore or switching to a new key
breaks that identity. See [signing and update checks](doc/build/building-and-packaging.md#31-apk-签名方案与更新身份).

Android display refresh rate is selectable in Extra Settings → System below
Preload: **High refresh (default)** requests the highest compatible rate,
**Request 60Hz** requests an exposed same-size 60Hz mode (including 59.94Hz), and
**Follow system** clears the app's Window preference and Surface frame-rate vote.
If Android exposes no compatible 60Hz target, the app clears its previous request
and leaves the display to the system; it does not substitute 50/90/120Hz or claim
that the display is locked. These choices do not change the game's FPS cap or VSync.

Requests require a resumed, focused Activity and a valid render `Surface`, and
are cancelled on pause, focus loss, or Surface destruction. Android 12+ uses
`Surface.setFrameRate(..., CHANGE_FRAME_RATE_ALWAYS)` with an exact Window mode
when available, or a refresh-rate-only preference with the mode ID cleared.
Unchanged requests do not re-vote on the same Surface; mode changes update or
clear the vote. Delayed verification checks the actual mode and Hz, without
`SurfaceControl`. The profile setting is `android_display_refresh_rate_mode`
(`high` / `60hz` / `system`); old high-refresh booleans migrate to `high` or
`system`. The in-game performance overlay offers Off (default), Minimal (FPS
only), Compact (FPS and graph), and Full (frame times, CPU/GPU graphs and renderer
details). Changes take effect on the next launch. The two lightweight layouts
require an updated full compatibility pack.
With the updated pack, Full shows **Render** (the applied render target, including
combat scaling) separately from **Window**. On a 2400×1080 canvas, the 1280×720
preset renders at 1600×720 to preserve the aspect ratio. The window stays 2400×1080.

Combat VFX reuse remains an explicit, room-local whitelist: damage numbers,
hit sparks, shivs, big slashes, and fire bursts, with idle limits of
16/8/8/2/2. Additional simultaneous effects are still fully created. Unknown
child scripts or foreign factory/lifecycle/tint patches keep the original
allocation path. This does not change effect counts, gameplay, preload scope,
or GC settings, and it does not remove first-use resource/shader work.

The fullscreen render-resolution preset is applied by the full compatibility
pack at game startup and can also be switched immediately from the in-game
Android settings page. The root Window keeps Godot `CanvasItems` scaling while
only its renderer-side target changes, so cards, controls, touch coordinates,
and other content retain the same relative layout. The effective target follows
the current CanvasItems aspect (for example, a 1280×720 preset becomes 1600×720
on a 2400×1080 attachment). Android Surface size and the high-refresh request are
left untouched; aspect-ratio, UI-scale, global-scale, and font-scale settings
continue to apply independently.

In landscape, the updated full compatibility pack fills gaps around original
Ancient event backgrounds when **Game Scale** is below 100%. Dialogue and
buttons stay at the chosen scale.

Extra Settings → Graphics → Graphics parameters → Rotation mode also offers
**Portrait (requires portrait UI MOD)**. It is opt-in; the default remains
**Follow system**, limited to landscape. Install and enable a compatible portrait
UI MOD separately before using it; the launcher does not supply a portrait UI.
With the updated full compat pack, portrait mode uses a 1080-wide logical canvas
whose height follows the physical portrait aspect. Stored landscape aspect and
UI-scale choices are retained but do not override this canvas; game scale and
font scale remain independent. Selecting a landscape mode restores the stored
aspect/UI-scale behavior. Render resolution remains a separate renderer setting.


### 7. ADB Automation Debugging
For connected-device debugging, the repository includes an ADB harness that can install the APK, push a payload/compat pack/MOD into app-private storage, run launch preparation, start the game, and collect logs or Perfetto traces:
```bash
tools/debug/sts2-adb-debug.sh build-install
tools/debug/sts2-adb-debug.sh status --pull
tools/debug/sts2-adb-debug.sh launch --mode perf --preload aggressive --logcat-duration 45 --perfetto 45 --pull
```
With the updated APK, `configure`, `prepare`, `launch` and `run` select `--profile PROFILE_ID` before changing settings or MODs. Pass JSON as one argument, e.g. `--settings-json '{"fps_limit":60}'`. For an older APK, select the profile in a separate `run --profile PROFILE_ID` request and verify it before sending overrides. See [`doc/build/adb-automation-debugging.md`](doc/build/adb-automation-debugging.md) for targeted MOD/compat/preload scenarios.

For [unattended gameplay profiling](doc/build/adb-automation-debugging.md#autoplay), use a dedicated, already initialized **isolated save + isolated MOD** profile on an authorized physical phone without a secure lock. `python3 tools/debug/autoplay.py -s SERIAL --profile PROFILE_ID --goal first-fight` verifies one fight and retrieves the frame records and logs. Omit `--goal first-fight` for a full run. It installs the existing importer only when its hash changes, and builds the ordinary test MOD separately. `python3 tools/debug/autoplay.py pull -s SERIAL` only reads existing records and logs.

On a dedicated test phone only, set `android.autoplay.sync_compat_serial=SERIAL` in `local.properties` to import the APK's full compatibility pack before each game and verify the staged DLL and overlay. This replaces the shared pack for **all profiles** on that phone, even if the installed version is newer. Leave unset to keep the installed pack.

Use `--scenario tools/debug/scenarios/card-screens.json` for reward and deck selection, `--goal first-shop` for a completed purchase, `--goal first-upgrade` for a rest-site upgrade, or `--goal floor --floor 3` to stop after floor three. The reports count actual screens and completed actions. `--cache isolated` restores shader and learning files after every run.

---

## More Documentation

If you want to contribute to development, understand how the compatibility packs work, or dive deeper into the architecture, please check the `doc/` directory:

- [Project Structure & Version Model](doc/architecture/project-structure.md)
- [Detailed Guide to Building & Packaging](doc/build/building-and-packaging.md)
- [ADB Automation Debugging](doc/build/adb-automation-debugging.md)
- [Runtime Loading & Compat Pack Lifecycle](doc/runtime/compat-pack-loading-flow.md)
- [Notes on Developing MOD Compatibility Patches](doc/modding/mod-and-compat-notes.md)
