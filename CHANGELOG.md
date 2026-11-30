# Changelog

All notable changes to **VulkanMod Next** are documented in this file.

---

## [0.4.0-alpha] - Minecraft 1.21.1 | NeoForge

First release under the **VulkanMod Next** name, adding native Vulkan Flywheel rendering, experimental Distant Horizons / Voxy LOD bridge support, a Sodium API compatibility layer, and shader/Veil stability fixes.

### Added
- **Native Vulkan Flywheel backend (`vulkanmod:vulkan`)**
  - Implemented native Vulkan instanced rendering for Flywheel (Create, Sable, and other Flywheel mods), enabled by default (`flywheelBackend` in `config/vulkanmod/config.json`, or override via `-Dvulkanmod.compat.sable.flywheel.experimental=true|false`).
  - Added Order-Independent Transparency (OIT) shaders and compositing, light cache and light LUT support, storage-buffer pipeline bindings, section rebuild queues, and block-entity/visual lifecycle bridges.
  - Added automatic recovery and demotion fallback so Flywheel reverts cleanly to its own backend selection if a Vulkan render pass fails.
- **Experimental External LOD Bridge (Distant Horizons & Voxy)**
  - Enabled the external Vulkan LOD terrain bridge by default (`-Dvulkanmod.compat.externalLod=experimental`; supports `safe` and `off`).
  - Added **Distant Horizons** adapter for versions `2.4.2-b`, `3.3.2`, and `3.3.3` (16-byte LOD vertex layout), enabled by default (`-Dvulkanmod.compat.distanthorizons=true|false`), with conflict detection against standalone DH-Vulkan bridges (`dhvulkanmod`, `distant-horizons-vulkanmod`).
  - Added opt-in **Voxy** adapter for versions `0.2.9-alpha`, `0.2.15-beta`, `0.2.16-beta`, and `0.2.19` (enable via `-Dvulkanmod.compat.voxy=true` with `externalLod=experimental`) and diagnostic warnings for Roxy.
- **Sodium API Compatibility Layer**
  - Added `net.caffeinemc.mods.sodium.api.*` compatibility classes (`VertexBufferWriter`, common vertex formats and attributes, `ColorABGR`, `ColorARGB`, `ColorMixer`, `ColorU8`, `NormI8`, `MatrixHelper`, `MemoryIntrinsics`, `SpriteUtil`) wired into `BufferBuilderM` so mods relying on Sodium's API can run without Sodium installed.
- **Documentation**
  - Added [`BUILD.md`](BUILD.md) covering single-version builds, automated GitHub Actions releases, manual multi-version builds (`1.20.1`, `1.21.1`, `1.21.11`), and local release packaging.
  - Converted project documentation to Markdown ([`README.md`](README.md), [`CHANGELOG.md`](CHANGELOG.md)).

### Changed
- **Rebranded to VulkanMod Next (`0.4.0-alpha`)**
  - Updated project metadata, `NOTICE`, `neoforge.mods.toml`, `UpdateChecker`, `CompatReport`, and UI localization strings to point to `BergaBruh/VulkanMod-Next`.
- **Release & Artifact Naming**
  - Updated build artifacts and CI release archives to `VulkanMod-Next-<loader>-<mc_version>-<version_base>-<channel>-<unixtime>` with optional `-Pbuild_unixtime` and `-Pmod_version` Gradle overrides.

### Fixed
- **Flywheel & Distant Horizons Coexistence**
  - Fixed shader compilation and Sable shader issues in the Vulkan Flywheel instancing path.
  - Fixed Flywheel block-entity rendering issues.
  - Resolved rendering conflicts when running Distant Horizons alongside Flywheel (`EarlyWindowCompat`, `LevelRendererMixin`, `VanillaSubLevelRenderDispatcherMixin`, `WindowMixin`, `VBO`).
- **Veil Fallback**
  - Added fallback to Vulkan when a Veil shader draw cannot be prepared (`ProgramDrawOrder`, `VeilProgramDraws`, `BufferUploaderM`).
- **SPIR-V Shader Compiler**
  - Fixed reading raw pointers and NUL-terminated buffers when releasing SPIR-V `#include` data in `SPIRVUtils`.

### Known Issues
- External LOD rendering (Distant Horizons / Voxy) is still experimental and may have visual artifacts on untested mod versions or setups; disable with `-Dvulkanmod.compat.externalLod=off` if needed.
- Tutorial notifications may flicker in the Essential Wardrobe.
- Moving Sable assemblies require additional testing.
- Further performance optimization and broader modpack compatibility testing are ongoing.

---

## [0.3.5-ALPHA] - Minecraft 1.21.1 | NeoForge *(Upstream: VulkanMod Reforged)*

This upstream update restored Essential's interface and previews, fixed upside-down loading backgrounds, and addressed several mod compatibility crashes.

### Compatibility Changes
- **Essential**
  - Added support for Essential 1.5.1's updated interface renderer.
  - Fixed missing or corrupted menu text and interface elements.
  - Fixed upside-down buttons and overlays.
  - Fixed blank Wardrobe player previews and bundle previews.
  - Corrected clipping when rendering players into offscreen textures.
  - Fixed texture-size checks attempting unnecessary GPU allocations.
- **Veil and Sable**
  - Fixed a crash caused by unavailable shader matrix uniforms.
  - Corrected shader-stage handling for supported Veil rendering paths.
  - Checked powered Aeronautics burner rendering with Sable and Veil.
- **Simply Swords and SimplyTooltips**
  - Fixed tooltips leaving other inventory items greyed out.
  - Restored rendering state after tooltip and item-preview drawing.
- **Scorched Guns**
  - Fixed a startup compatibility crash with the Scorched Guns 1.0.2 port.
  - Updated rendering-hook detection to handle differences between versions.

### Rendering Changes
- Unified viewport orientation handling across screen and offscreen targets.
- Corrected positioning for partial viewports.
- Preserved viewport state when switching or restoring render targets.
- Fixed framebuffer activation when a mod attaches its textures after binding the framebuffer.
- Preserved the screen's orientation when another framebuffer shares its color texture.

### Fixed
- Blurred world-loading panoramas appearing upside down.
- Offscreen previews being clipped using window coordinates.
- Crashes involving missing texture uploads.
- Repeated resize callbacks causing rendering re-entry.
- Incorrect viewport dimensions being returned to mods.

---

Install the production JAR for Minecraft 1.21.1 with NeoForge. Source archives are provided separately. See `SHA256SUMS.txt` attached to each GitHub Release for download checksums.

Licensed under **LGPL-3.0-only**. Corresponding source and build scripts accompany every release. See [`LICENSE`](LICENSE), [`COPYING`](COPYING), and [`NOTICE`](NOTICE).
