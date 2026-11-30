# VulkanMod Next

A Vulkan rendering engine for Minecraft on **NeoForge** and **Fabric**, forked from [VulkanMod](https://github.com/xCollateral/VulkanMod) and [VulkanMod Reforged](https://github.com/TrulyRin/VulkanMod-Reforged).

> **Alpha Status (`0.4.0-alpha`)**
> Active development targets **Minecraft 1.21.1** (Java 21) via a multiloader architecture (`common/`, `neoforge/`, `fabric/`). Compatibility checks cover specific tested mod versions rather than every modpack.

## Highlights

- **Native Vulkan renderer** — replaces Minecraft's OpenGL rendering pipeline using LWJGL Vulkan, `shaderc`, VMA, and bundled MoltenVK for macOS (x64 & arm64).
- **Native Vulkan Flywheel backend** — instanced rendering backend (`vulkanmod:vulkan`) with Order-Independent Transparency (OIT), light cache/LUT support, Sable shader integration, and automatic recovery/fallback to Flywheel's default backend if a render pass fails.
- **External LOD bridge (experimental)** — experimental Vulkan LOD rendering support for **Distant Horizons** (`2.4.2-b`, `3.3.2`, `3.3.3`) enabled by default, plus opt-in support for **Voxy** (`0.2.9-alpha`, `0.2.15-beta`, `0.2.16-beta`, `0.2.19`).
- **Sodium API compatibility layer** — implements common `net.caffeinemc.mods.sodium.api.*` vertex writer, format, color, and math utilities so mods depending on Sodium's API can run without Sodium installed.
- **Expanded mod compatibility** — compatibility fixes and fallback paths for Essential, Veil & Sable, Create/Flywheel, Simply Swords & SimplyTooltips, Scorched Guns, and more.

## Requirements

| Requirement | Version / Notes |
|---|---|
| **Minecraft** | `1.21.1` (primary branch) |
| **Mod Loader** | NeoForge `21.1.x` (built against `21.1.228`) or Fabric Loader `>= 0.16.0` + Fabric API (`1.21.1`) |
| **Java** | Java `21` (`17` for the experimental `1.20.1` branch) |
| **GPU / Drivers** | Vulkan-capable GPU with up-to-date drivers (MoltenVK is bundled for macOS) |

## Downloads & Installation

1. Download the production JAR for your loader from [GitHub Releases](https://github.com/BergaBruh/VulkanMod-Next/releases):
   - NeoForge: `VulkanMod-Next-neoforge-1.21.1-*.jar`
   - Fabric: `VulkanMod-Next-fabric-1.21.1-*.jar` (also requires Fabric API)
2. Optionally verify the download against `SHA256SUMS.txt` attached to the release.
3. Place the JAR in your Minecraft instance's `mods/` folder.

> Source archives (`*-sources.jar` and `*-source.zip`) are published separately alongside each release and are not meant to be placed in `mods/`.

## Runtime Compatibility Options

Most compatibility features work out of the box. You can override specific bridges using JVM flags (for example in your launcher's JVM arguments):

| JVM Property | Default | Values / Description |
|---|---|---|
| `-Dvulkanmod.compat.externalLod` | `experimental` | `experimental` (enable Vulkan LOD bridge), `safe` (bypass external LOD renderer), `off` (disable LOD bridge) |
| `-Dvulkanmod.compat.distanthorizons` | `true` | `true` / `false` — enable or disable the Distant Horizons LOD bridge |
| `-Dvulkanmod.compat.voxy` | `false` | `true` / `false` — opt in to the experimental Voxy LOD bridge (requires `externalLod=experimental`) |
| `-Dvulkanmod.compat.sable.flywheel.experimental` | *(config)* | `true` / `false` — override `flywheelBackend` in `config/vulkanmod/config.json` (enabled by default) |

## Known Incompatible Mods

Mods that replace Minecraft's OpenGL renderer or inject custom OpenGL shader pipelines conflict with VulkanMod Next:

- **Renderer / shader mods:** Sodium, Embeddium, Rubidium, Iris, Oculus, OptiFine, OptiFabric, Canvas, ImmediatelyFast, Exordium
- **Conflicting LOD bridges / add-ons:** `dhvulkanmod`, `distant-horizons-vulkanmod`, Roxy (requires Sodium >= 0.6.13 and OpenGL 4.6 compute/indirect draws)

## Building from Source

Quick build on the current branch (`1.21.1` multiloader, requires Java 21):

```bash
./gradlew assembleAll verifyAll
```

On Windows PowerShell:

```powershell
.\gradlew.bat assembleAll verifyAll
```

Output JARs are written to `neoforge/build/libs/` and `fabric/build/libs/`. You can also build one loader individually (`:neoforge:assemble :neoforge:verifyBundledLwjgl` or `:fabric:assemble :fabric:verifyBundledLwjgl`).

For full instructions — including **manual builds across multiple Minecraft versions**, Gradle version overrides, GitHub Actions CI releases, local release packaging, and development runs — see **[BUILD.md](BUILD.md)**.

## Changelog

See **[CHANGELOG.md](CHANGELOG.md)** for release history and changes in `0.4.0-alpha`.

## Attribution & License

- Unofficial modified fork of [VulkanMod](https://github.com/xCollateral/VulkanMod) by **xCollateral** and contributors, and [VulkanMod Reforged](https://github.com/TrulyRin/VulkanMod-Reforged) by **Rindw (TrulyRin)**.
- Maintained by **BergaBruh**. See **[NOTICE](NOTICE)** for full attribution and modification history.
- Licensed under **LGPL-3.0-only**. See **[LICENSE](LICENSE)** and **[COPYING](COPYING)** for full license terms. Corresponding source archives and build scripts accompany every release.
