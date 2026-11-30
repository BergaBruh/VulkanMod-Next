# Building VulkanMod Next

This guide covers building **VulkanMod Next** from source, reproducing the GitHub Actions release pipeline locally, and manually building across multiple Minecraft versions.

## Table of Contents

- [Prerequisites](#prerequisites)
- [Quick Build (Current Branch)](#quick-build-current-branch)
- [Build Configuration & Version Naming](#build-configuration--version-naming)
- [Automated CI Releases (GitHub Actions)](#automated-ci-releases-github-actions)
- [Manual Multi-Version Builds](#manual-multi-version-builds)
  - [Version & Branch Matrix](#version--branch-matrix)
  - [Option 1: Sequential Builds Across Version Branches](#option-1-sequential-builds-across-version-branches)
  - [Option 2: Isolated Multi-Version Builds with Git Worktrees](#option-2-isolated-multi-version-builds-with-git-worktrees)
  - [Updating NeoForge or Parchment Versions on 1.21.1](#updating-neoforge-or-parchment-versions-on-1211)
- [Packaging a Release Bundle Locally](#packaging-a-release-bundle-locally)
- [Development Runs](#development-runs)
- [Troubleshooting](#troubleshooting)

---

## Prerequisites

- **Git**
- **JDK 21** — required for Minecraft `1.21.1` (`common`, `neoforge`, `fabric`) and `1.21.11`.
- **JDK 17** — required if you also build the `1.20.1` branch (Forge / LegacyForge).
- **Internet access** on first build to download Gradle `8.10.2`, NeoForge/NeoForm/Fabric Loom/Fabric API/Minecraft artifacts, Parchment mappings, LWJGL `3.3.3`, and compile-only dependencies from Maven Central, NeoForged Maven, Fabric Maven, ParchmentMC, SpongePowered, and Modrinth Maven.
  - Note: `libs/flywheel-neoforge-1.21.1-1.0.6.jar` is already included in the repository on the `1.21.1` branch.

You do **not** need a globally installed Gradle; always use the included Gradle Wrapper (`./gradlew` on Linux/macOS, `.\gradlew.bat` on Windows).

---

## Quick Build (Current Branch)

Clone the repository and build both NeoForge and Fabric production JARs plus LWJGL verification on the default `1.21.1` multiloader branch (`common/`, `neoforge/`, `fabric/`). If `java` is not already in your `PATH`, set `JAVA_HOME` to your JDK 21 installation first.

**Linux / macOS:**
```bash
git clone https://github.com/BergaBruh/VulkanMod-Next.git
cd VulkanMod-Next
# export JAVA_HOME="/path/to/jdk-21"   # uncomment if JDK 21 is not in PATH
chmod +x gradlew
./gradlew assembleAll verifyAll
```

**Windows (PowerShell):**
```powershell
git clone https://github.com/BergaBruh/VulkanMod-Next.git
cd VulkanMod-Next
# $env:JAVA_HOME = "C:\path\to\jdk-21" # uncomment if JDK 21 is not in PATH
.\gradlew.bat assembleAll verifyAll
```

To build a single loader only:

```bash
# NeoForge only
./gradlew :neoforge:assemble :neoforge:verifyBundledLwjgl

# Fabric only
./gradlew :fabric:assemble :fabric:verifyBundledLwjgl
```

### What the Build Produces

Artifacts are generated per loader:

- `neoforge/build/libs/VulkanMod-Next-neoforge-<mc_version>-<base>-<channel>-<unixtime>.jar` — NeoForge production mod JAR.
- `neoforge/build/libs/VulkanMod-Next-neoforge-<mc_version>-<base>-<channel>-<unixtime>-sources.jar` — NeoForge + common Java sources JAR.
- `fabric/build/libs/VulkanMod-Next-fabric-<mc_version>-<base>-<channel>-<unixtime>.jar` — Remapped Fabric production mod JAR.
- `fabric/build/libs/VulkanMod-Next-fabric-<mc_version>-<base>-<channel>-<unixtime>-sources.jar` — Remapped Fabric + common Java sources JAR.

During packaging:
1. Both `:neoforge` and `:fabric` bundle LWJGL `3.3.3` (`lwjgl-vulkan`, `lwjgl-shaderc`, `lwjgl-vma`) and platform natives (`natives-windows`, `natives-linux`, `natives-macos`, `natives-macos-arm64`, including macOS MoltenVK) via JarJar (`neoforge`) or Fabric Jar-in-Jar (`fabric`).
2. `:neoforge` strips `module-info.class` from embedded LWJGL JARs and normalizes `META-INF/jarjar/metadata.json` artifact identifiers; `:fabric` bundles MixinExtras alongside `vulkanmod.accesswidener` and `vulkanmod.refmap.json`.
3. Both JARs embed `LICENSE`, `COPYING`, and `NOTICE`.

The `:neoforge:verifyBundledLwjgl` and `:fabric:verifyBundledLwjgl` tasks (`verifyAll`) validate that every required LWJGL/native archive, `VK.class`, `libMoltenVK.dylib` (x64 & arm64), and loader metadata are present without duplicate embedded IDs.

---

## Build Configuration & Version Naming

Version and target metadata live in [`gradle.properties`](gradle.properties):

```properties
minecraft_version=1.21.1
neo_version=21.1.228
neo_form_version=1.21.1-20240808.144430
parchment_minecraft_version=1.21.1
parchment_mappings_version=2024.11.17

fabric_loader_version=0.16.9
fabric_api_version=0.110.0+1.21.1
lwjgl_version=3.3.3
mixinextras_version=0.5.3

mod_id=vulkanmod
mod_version_base=0.4.0
mod_version_channel=alpha
maven_group=net.rindw.vulkanmodfork
archives_base_name=VulkanMod-Next
```

By default, root `build.gradle` computes:
- `modCoreVersion`: `<mod_version_base>-<mod_version_channel>-<build_unixtime>` (used for JAR filenames across both `:neoforge` and `:fabric`)
- `resolvedModVersion`: `<modCoreVersion>+<minecraft_version>` (expanded into `META-INF/neoforge.mods.toml` and `fabric.mod.json`)

You can override these from the command line without editing `gradle.properties`:

```bash
# Pin a specific UTC Unix timestamp (matches CI; updates both JAR filenames and embedded version)
./gradlew assembleAll verifyAll -Pbuild_unixtime=1764450000

# Override only the embedded mod version in neoforge.mods.toml / fabric.mod.json (JAR filenames still use modCoreVersion)
./gradlew assembleAll verifyAll -Pmod_version=0.4.0-alpha+1.21.1
```

---

## Automated CI Releases (GitHub Actions)

The repository includes [`.github/workflows/release.yml`](.github/workflows/release.yml) (**Build and release**), which runs on `ubuntu-22.04` with both JDK 17 and JDK 21 preinstalled.

### Triggers

- **Automatic on push** to any version release branch: `1.20.1`, `1.21.1`, or `1.21.11`.
  - Pushing to `main` does **not** automatically publish a release.
- **Manual trigger (`workflow_dispatch`)** from the **Actions -> Build and release -> Run workflow** menu in GitHub on any selected branch.

### What CI Does

1. Validates the Gradle wrapper and installs Microsoft OpenJDK `17` and `21`.
2. Reads `minecraft_version`, `mod_version_base`, and `mod_version_channel` from `gradle.properties` and computes a UTC timestamp (`date -u +%s`).
3. Runs:
   ```bash
   ./gradlew :neoforge:assemble :neoforge:verifyBundledLwjgl :fabric:assemble :fabric:verifyBundledLwjgl -Pbuild_unixtime="$unixtime" --no-daemon --console=plain --max-workers=2
   ```
4. Copies production and sources JARs from `neoforge/build/libs/` and `fabric/build/libs/` into `build/release/` (removing unremapped `-dev.jar` / `-dev-sources.jar`), creates a corresponding source archive via `git archive` (`VulkanMod-Next-multiloader-<mc>-<version>-source.zip`), and writes `SHA256SUMS.txt`.
5. Uploads `build/release/` as a workflow artifact and publishes a GitHub **prerelease** tagged `mc-<minecraft_version>-<short_sha>` using [`.github/release-notes.txt`](.github/release-notes.txt).

---

## Manual Multi-Version Builds

Because Minecraft versions differ substantially in mod loader plugins, mappings, and JDK requirements, each supported Minecraft line is maintained on its own branch rather than as a single Gradle subproject.

### Version & Branch Matrix

Currently, **VulkanMod Next** actively maintains **Minecraft 1.21.1** (`common/`, `neoforge/`, `fabric/`) on `main`. The `1.20.1` and `1.21.11` entries below reflect the version branches referenced by [`.github/workflows/release.yml`](.github/workflows/release.yml) from upstream (`TrulyRin/VulkanMod-Reforged`) — they do not yet carry `VulkanMod Next` changes, and the same multi-version workflow applies to any future version branches added to `BergaBruh/VulkanMod-Next`.

| Minecraft Version | Loader | Branch / Source | Required JDK | Gradle Plugin | Recommended Build Command |
|---|---|---|---|---|---|
| **1.21.1** *(active)* | NeoForge (`21.1.228`) + Fabric (`0.16.9`) | `main` (`origin`) / `1.21.1` | **Java 21** | `net.neoforged.moddev` + `fabric-loom` | `./gradlew assembleAll verifyAll` |
| **1.20.1** *(upstream legacy)* | Forge / LegacyForge (`1.20.1-47.1.106`) | `1.20.1` (`upstream`) | **Java 17** | `net.neoforged.moddev.legacyforge` | `./gradlew assemble` |
| **1.21.11** *(upstream experimental)* | NeoForge (`21.11.45`) | `1.21.11` (`upstream`) | **Java 21** | `net.neoforged.moddev` | `./gradlew assemble verifyBundledLwjgl` |

> **Note:** If you want to build upstream `1.20.1` or `1.21.11` locally alongside `main`, add and fetch the upstream remote first:
> ```bash
> git remote add upstream https://github.com/TrulyRin/VulkanMod-Reforged.git
> git fetch upstream
> ```
> Note that `1.20.1` runs `assemble` only (it does not define `verifyBundledLwjgl`) and requires JDK 17 (`JAVA_HOME` or `JAVA_HOME_17_X64`).

---

### Option 1: Sequential Builds Across Version Branches

Use this approach when you want to build multiple Minecraft versions one after another in a single checkout and collect all JARs into one output folder (`dist/`).

#### Linux / macOS (Bash)

```bash
set -euo pipefail

# Adjust paths to your installed JDK 17 and JDK 21
export JAVA_HOME_17="/path/to/jdk-17"
export JAVA_HOME_21="/path/to/jdk-21"

OUT_DIR="$(pwd)/dist"
UNIXTIME="$(date -u +%s)"
mkdir -p "$OUT_DIR"

build_branch() {
  local ref="$1"
  local java_home="$2"
  local tasks="$3"

  git checkout "$ref"
  chmod +x gradlew
  JAVA_HOME="$java_home" ./gradlew clean $tasks \
    -Pbuild_unixtime="$UNIXTIME" \
    --no-daemon --console=plain --max-workers=2

  local mc
  mc=$(sed -n 's/^minecraft_version[[:space:]]*=[[:space:]]*//p' gradle.properties | tr -d '\r')
  mkdir -p "$OUT_DIR/$mc"
  if [ -d "neoforge/build/libs" ]; then
    cp neoforge/build/libs/*"${UNIXTIME}"*.jar "$OUT_DIR/$mc/" 2>/dev/null || true
    cp fabric/build/libs/*"${UNIXTIME}"*.jar "$OUT_DIR/$mc/" 2>/dev/null || true
    rm -f "$OUT_DIR/$mc/"*-dev.jar "$OUT_DIR/$mc/"*-dev-sources.jar
  else
    cp build/libs/*.jar "$OUT_DIR/$mc/"
  fi
}

# Build primary 1.21.1 multiloader branch (NeoForge + Fabric)
build_branch "main" "$JAVA_HOME_21" "assembleAll verifyAll"

# Optional: build 1.20.1 (Forge) and 1.21.11 (NeoForge) if those branches are present
# build_branch "1.20.1"  "$JAVA_HOME_17" "assemble"
# build_branch "1.21.11" "$JAVA_HOME_21" "assemble verifyBundledLwjgl"

echo "Built artifacts saved in: $OUT_DIR"
```

#### Windows (PowerShell)

```powershell
$ErrorActionPreference = "Stop"

# Adjust paths to your installed JDK 17 and JDK 21
$Jdk17 = "C:\Program Files\Eclipse Adoptium\jdk-17"
$Jdk21 = "C:\Program Files\Eclipse Adoptium\jdk-21"

$OutDir = Join-Path (Get-Location) "dist"
$UnixTime = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

function Build-Branch {
    param(
        [string]$Ref,
        [string]$JavaHome,
        [string[]]$Tasks
    )

    git checkout $Ref
    $env:JAVA_HOME = $JavaHome
    & .\gradlew.bat clean @Tasks "-Pbuild_unixtime=$UnixTime" --no-daemon --console=plain --max-workers=2
    if ($LASTEXITCODE -ne 0) { throw "Gradle build failed for $Ref" }

    $mc = (Select-String -Path gradle.properties -Pattern '^minecraft_version\s*=\s*(.+)$').Matches[0].Groups[1].Value.Trim()
    $targetDir = Join-Path $OutDir $mc
    New-Item -ItemType Directory -Force -Path $targetDir | Out-Null
    if (Test-Path "neoforge\build\libs") {
        Copy-Item "neoforge\build\libs\*$UnixTime*.jar" -Destination $targetDir -Force -ErrorAction SilentlyContinue
        Copy-Item "fabric\build\libs\*$UnixTime*.jar" -Destination $targetDir -Force -ErrorAction SilentlyContinue
        Remove-Item "$targetDir\*-dev.jar", "$targetDir\*-dev-sources.jar" -ErrorAction SilentlyContinue
    } else {
        Copy-Item "build\libs\*.jar" -Destination $targetDir -Force
    }
}

# Build primary 1.21.1 multiloader branch (NeoForge + Fabric)
Build-Branch -Ref "main" -JavaHome $Jdk21 -Tasks @("assembleAll", "verifyAll")

# Optional: build 1.20.1 (Forge) and 1.21.11 (NeoForge) if those branches are present
# Build-Branch -Ref "1.20.1"  -JavaHome $Jdk17 -Tasks @("assemble")
# Build-Branch -Ref "1.21.11" -JavaHome $Jdk21 -Tasks @("assemble", "verifyBundledLwjgl")

Write-Host "Built artifacts saved in: $OutDir"
```

---

### Option 2: Isolated Multi-Version Builds with Git Worktrees

If you regularly build or develop across multiple Minecraft versions, `git worktree` avoids switching branches in your main working directory and keeps each version's Gradle `build/` directory separate:

```bash
# Create isolated worktrees alongside your repository
git worktree add ../VulkanMod-Next-1.20.1  1.20.1
git worktree add ../VulkanMod-Next-1.21.11 1.21.11

# Build 1.21.1 (NeoForge + Fabric) in the current checkout (Java 21)
./gradlew assembleAll verifyAll

# Build 1.20.1 in its worktree (Java 17)
(cd ../VulkanMod-Next-1.20.1 && JAVA_HOME="$JAVA_HOME_17" ./gradlew assemble)

# Build 1.21.11 in its worktree (Java 21)
(cd ../VulkanMod-Next-1.21.11 && JAVA_HOME="$JAVA_HOME_21" ./gradlew assemble verifyBundledLwjgl)
```

When you are done, remove the extra worktrees cleanly:

```bash
git worktree remove ../VulkanMod-Next-1.20.1
git worktree remove ../VulkanMod-Next-1.21.11
```

---

### Updating NeoForge or Parchment Versions on 1.21.1

To build against a different NeoForge `21.1.x` release or Parchment snapshot on the `1.21.1` branch without changing code:

1. Edit [`gradle.properties`](gradle.properties):
   - `neo_version` (currently `21.1.228`)
   - `parchment_mappings_version` (currently `2024.11.17`)
2. Verify that the dependency range in [`neoforge/src/main/resources/META-INF/neoforge.mods.toml`](neoforge/src/main/resources/META-INF/neoforge.mods.toml) (`[21.1,21.2)` for NeoForge and `[1.21.1,1.21.2)` for Minecraft) matches your target.
3. Rebuild with `./gradlew clean assembleAll verifyAll`.

---

## Packaging a Release Bundle Locally

To match the exact layout published by GitHub Actions on the `1.21.1` branch (including the LGPL-3.0-only corresponding source archive and checksums), filter copied JARs by `$version` so older timestamped builds in `*/build/libs/` are not mixed into `build/release/`:

> **Note:** This snippet reads `mod_version_base` and `mod_version_channel` from `gradle.properties` on the `VulkanMod Next` (`1.21.1`) branch. Older upstream `1.20.1` and `1.21.11` branches use a single `mod_version` key instead.

**Linux / macOS:**
```bash
set -euo pipefail

mc=$(sed -n 's/^minecraft_version[[:space:]]*=[[:space:]]*//p' gradle.properties | tr -d '\r')
base=$(sed -n 's/^mod_version_base[[:space:]]*=[[:space:]]*//p' gradle.properties | tr -d '\r')
channel=$(sed -n 's/^mod_version_channel[[:space:]]*=[[:space:]]*//p' gradle.properties | tr -d '\r')
unixtime=$(date -u +%s)
version="${base}-${channel}-${unixtime}"

./gradlew :neoforge:assemble :neoforge:verifyBundledLwjgl :fabric:assemble :fabric:verifyBundledLwjgl \
  -Pbuild_unixtime="$unixtime" --no-daemon --console=plain --max-workers=2

rm -rf build/release && mkdir -p build/release
cp neoforge/build/libs/*"${version}"*.jar build/release/
cp fabric/build/libs/*"${version}"*.jar build/release/
rm -f build/release/*-dev.jar build/release/*-dev-sources.jar
git archive --format=zip HEAD -o "build/release/VulkanMod-Next-multiloader-${mc}-${version}-source.zip"
(cd build/release && sha256sum *.jar *.zip > SHA256SUMS.txt)
```

**Windows (PowerShell):**
```powershell
$ErrorActionPreference = "Stop"

$props = @{}
Get-Content gradle.properties | Where-Object { $_ -match '^\s*([^#=]+?)\s*=\s*(.+?)\s*$' } | ForEach-Object {
    $props[$Matches[1]] = $Matches[2]
}
$unixtime = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$version = "$($props.mod_version_base)-$($props.mod_version_channel)-$unixtime"
$sourceZip = "build/release/VulkanMod-Next-multiloader-$($props.minecraft_version)-$version-source.zip"

.\gradlew.bat :neoforge:assemble :neoforge:verifyBundledLwjgl :fabric:assemble :fabric:verifyBundledLwjgl `
  "-Pbuild_unixtime=$unixtime" --no-daemon --console=plain --max-workers=2
if ($LASTEXITCODE -ne 0) { throw "Gradle build failed" }

Remove-Item -Recurse -Force build\release -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force build\release | Out-Null
Copy-Item "neoforge\build\libs\*$version*.jar" build\release\
Copy-Item "fabric\build\libs\*$version*.jar" build\release\
Remove-Item "build\release\*-dev.jar", "build\release\*-dev-sources.jar" -ErrorAction SilentlyContinue
git archive --format=zip HEAD -o $sourceZip

Get-ChildItem build\release\* -Include *.jar, *.zip | ForEach-Object {
    $hash = (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $($_.Name)"
} | Set-Content -Encoding ascii build\release\SHA256SUMS.txt
```

---

## Development Runs

Launch Minecraft directly from Gradle for local testing:

```bash
# NeoForge development client (uses ZGC, -ea, and externalLod=experimental by default)
./gradlew :neoforge:runClient

# Fabric development client
./gradlew :fabric:runClient

# Override compatibility flags during testing
./gradlew :neoforge:runClient -Dvulkanmod.compat.externalLod=off
./gradlew :fabric:runClient -Dvulkanmod.compat.sable.flywheel.experimental=false

# Dedicated server / data generation (NeoForge)
./gradlew :neoforge:runServer
./gradlew :neoforge:runData
```

---

## Troubleshooting

- **Gradle selects the wrong JDK:**
  Set `JAVA_HOME` explicitly to JDK 21 (for `1.21.1` / `1.21.11`) or JDK 17 (for `1.20.1`). On the `1.20.1` branch, Gradle also checks `JAVA_HOME_17_X64` and `JAVA_HOME_21_X64` via `org.gradle.java.installations.fromEnv`.
- **Permission denied on `./gradlew` (Linux/macOS):**
  Run `chmod +x gradlew` before invoking Gradle.
- **High memory usage or slow parallel builds:**
  `gradle.properties` sets `org.gradle.jvmargs=-Xmx3G` and `org.gradle.parallel=true`. On lower-RAM machines, pass `--no-daemon --max-workers=2` (same flags used in CI).
- **`Task 'verifyBundledLwjgl' not found` on `1.20.1`:**
  Only the `1.21.1` and `1.21.11` branches define `verifyBundledLwjgl`. On `1.20.1`, run `./gradlew assemble`.
- **`git archive` excludes untracked edits:**
  `git archive HEAD` packages the committed tree at `HEAD`. Commit your changes before creating a release source zip.
