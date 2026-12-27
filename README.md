# BlueMap-Compact

> Fork of [BlueMap-Minecraft/BlueMap](https://github.com/BlueMap-Minecraft/BlueMap) focused on **pure-Java lossless 3D tile compression (PRBM v4)**, pluggable lowres image formats (`LowresFormat.REGISTRY`), optional activity-based hires culling, and a live network telemetry meter (`Stats.js`).

## Key Changes (Zero New Core Dependencies)

- **PRBM v4 (BMT L3) — 100% lossless 3D tile format** (`PRBMWriter.java` + `PRBMLoader.js`):
  - **L1**: Implicit per-quad indexing (4 verts/quad instead of 6, `O(1)` shared procedural index buffer on the client — `-33.3%` VRAM).
  - **L2**: Lossless Class A full-block face-stream grouped by `(dir, material)` with delta varints, exact 4×2-bit AO, packed light, 3-bit UV rotation/flip, and per-tile RGB tint palette.
  - **L3**: Per-tile dynamic lossless `float32` template instancing for non-unit / rotated escape geometry (game-version & mod agnostic, `0.000000` error).
  - Deterministic `isRandomOffset()` plant jitter moved to the browser via `sunlight` bit 4 (`0x10`) + exact 64-bit `BigInt` `hashToFloat(x, z, seed)` in `TileLoader.js` (`0` bytes on wire).
  - Full backwards compatibility with PRBM `v1`, `v2`, `v3`, and `v4`.
- **`LowresFormat.REGISTRY`**: Pluggable lowres tile image format API mirroring `Compression.REGISTRY` (built-in pure-Java `bluemap:png`; addons register formats like lossless WebP).
- **`activity-mask` (`02-feat-activity-mask`)**: Standalone O(1) region/chunk precondition (`InhabitedTime`, POI/player activity) to render full 3D hires only around active areas.
- **`lowres-fill-masked` (`03-feat-lowres-fill-masked`)**: Optional fast top-only 2D lowres fill for masked-out tiles so the entire world remains navigable in flat/lowres view.
- **`Stats.js` `NET` panel**: Live `KB/s` and total wire bytes counter in the webapp debug panel.

## Companion Addons (drop into `config/packs/`)

- **[BlueMapZstd](https://github.com/z0z0r4/BlueMapZstd)** — Native `zstd-jni` levels `1..22` (`bluemap-zstd:zstd-6`, etc.). Works on **both** official upstream BlueMap and `BlueMap-Compact`.
- **[BlueMapWebP](https://github.com/z0z0r4/BlueMapWebP)** — Lossless WebP lowres tiles (`bluemap-webp:webp`, exact 16-bit heightmap preservation) for `BlueMap-Compact`.

## Pre-Render Estimate & Benchmark

```bash
# Instant multi-threaded world scan (no resourcepack download, <50 MiB RAM even on huge worlds)
java -jar bluemap-cli-compact.jar -c config --estimate

# With isolated temp-dir benchmark sample for measured throughput, 4K disk size, and ETA
java -jar bluemap-cli-compact.jar -c config --estimate --benchmark-sample 64
```

## Measured Benchmark (12 Regions, Real Water & Lava, 4 Threads)

| Configuration | Pure Render | Hires Tiles | Hires Wire | Lowres (38) | Total Disk (`du -sb`) |
|---|---:|---:|---:|---:|---:|
| Baseline (`v1` + `gzip-6` + PNG) | 172 s | 1,024 | 54.83 MiB | 814 KiB (PNG) | **56.18 MiB** |
| **Compact L3 Full 3D** (`v4` + `zstd-6` + WebP) | **162 s** | 1,024 | **6.86 MiB (`7.99×`)** | 510 KiB (WebP) | **7.86 MiB (`7.14×`)** |
| **Compact L3 + Activity R=128** | **76 s (`2.26×`)** | 262 | **1.99 MiB (`27.6×`)** | 510 KiB (WebP) | **2.99 MiB (`18.8×`)** |

*Pure-Java `bluemap-cli-pure-fork.jar`: **7.2 MiB** (no `zstd-jni` or `webp-imageio` bundled).*

---

[![title-banner](https://bluecolored.de/paste/BluemapBanner.png)](https://bluemap.bluecolored.de/)

<div align="center">

create **3D**-maps of your Minecraft worlds and display them in your browser  
**>> [DEMO MAP](https://bluecolored.de/bluemap) <<**


[![GitHub issues](https://img.shields.io/github/issues-raw/BlueMap-Minecraft/BlueMap)](https://github.com/orgs/BlueMap-Minecraft/projects/2)
[![GitHub all releases](https://img.shields.io/github/downloads/BlueMap-Minecraft/BlueMap/total)](https://github.com/BlueMap-Minecraft/BlueMap/releases)
[![GitHub release (latest by date)](https://img.shields.io/github/v/release/BlueMap-Minecraft/BlueMap)](https://github.com/BlueMap-Minecraft/BlueMap/releases/latest)
[![Discord](https://img.shields.io/discord/665868367416131594?label=discord)](https://discord.gg/zmkyJa3)

</div>

<br>
<br>

## What is BlueMap
BlueMap is a program that reads your Minecraft world files and generates not only a map, but also 3D-models of the whole surface.
With the web-app you then can look at those in your browser and basically view the world as if you were ingame! 
Or just look at it from far away to get an overview.

[![screenshot](https://bluecolored.de/paste/BlueMapScreenshot.jpg?2)](https://bluecolored.de/bluemap)

BlueMap comes as a Spigot/Paper or Sponge Plugin, as a Fabric or Forge-Mod and you can also use BlueMap without any Server
from the Command-Line as a standalone tool.

If installed as a Plugin/Mod, BlueMap **renders asynchronously** to your MinecraftServer-Thread. 
This means at no time it will block your server-thread directly. 
So as long as your CPU is not fully utilized, your server should not be slowed down while BlueMap is rendering.


## Using BlueMap
You can download BlueMap from [here](https://github.com/BlueMap-Minecraft/BlueMap/releases).  
Read the [installation instructions](https://bluemap.bluecolored.de/wiki/getting-started/Installation.html) to get started!

Here you can see how many servers are using BlueMap:

[![BlueMap Graph](https://metrics.bluecolored.de/bluemap/graph.php?1)](https://metrics.bluecolored.de/)

## Development
### Clone
If you have git installed, simply use the command `git clone --recursive https://github.com/BlueMap-Minecraft/BlueMap.git` to clone BlueMap.

### Build
In order to build BlueMap you simply need to run the `./gradlew release` command in BlueMap's root directory.
You can find the compiled JAR files in `./build/release`.

### Issues
You found a bug, have another issue?  
First, make sure it's not on your end, if you are unsure you can always ask about it in our [Discord](https://bluecolo.red/map-discord).  
If you are sure it's a bug on BlueMap's end, you can create an issue [here](https://github.com/BlueMap-Minecraft/BlueMap/issues).
Make sure to follow the [contributing guidelines](.github/CONTRIBUTING.md) when creating an issue.

### Contributing
See the [contributing guidelines](.github/CONTRIBUTING.md).

## Links
**TODO-List:** https://github.com/orgs/BlueMap-Minecraft/projects/2  
**Wiki:** https://bluecolo.red/map-wiki  
**Discord:** https://bluecolo.red/map-discord  
**Reddit:** https://www.reddit.com/r/BlueMap  

---

[![JetBrainsLogo](https://bluemap.bluecolored.de/assets/jetbrains.svg)](https://www.jetbrains.com/?from=BlueMap)<br>
<br>
Special thanks to [JetBrains](https://www.jetbrains.com/?from=BlueMap) for giving out an OpenSource-Licence for BlueMap development!
