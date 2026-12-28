# BlueMap-Compact

> Fork of [BlueMap-Minecraft/BlueMap](https://github.com/BlueMap-Minecraft/BlueMap) focused on **pure-Java 3D tile compression (PRBM v4 voxel-column + folded `sig_dict`)**, pluggable lowres image formats (`LowresFormat.REGISTRY`), optional activity-based hires culling, and a live network telemetry meter (`Stats.js`).

## Key Changes (Zero New Core Dependencies, Zero Geometry Culling)

- **PRBM v4 — self-contained Voxel-Column + Folded `sig_dict` 3D tile format** (`PRBMWriter.java` + `PRBMLoader.js`):
  - Occupied voxels sorted in `(bz, bx, by)` column order — `(bx, by, bz)` encoded **once per voxel**.
  - Per-tile folded `sig_dict` packs Class-A `(dir, uvId, diagFlip, randYRot4, mat, hasTint)` + Escape `(tid, hasTint)` + exact Java **1-bit `isOccluder`** flag (no separate `ca_flags` or `inst_coords` streams).
  - Fixes `matchAxisDir` so `-128` signed-byte normals (`-X/-Y/-Z`) promote to Class A.
  - **`hires-client-ao: true`** (default in `map.conf`): omits wire AO (reconstructed on the client via flat open-addressed `Int32Array` occluder hash set), deterministically derives quad AO diagonal (`diagFlip`), uses compact `i16` template coords + 3-bit light + 6-bit tint. Set `hires-client-ao: false` for lossless AO, `f32` templates, 4-bit light, and 8-bit RGB.
  - **Auto `VariantSet` Y-rot unbaking**: detects equal-weight pure Y-axis `[0, 90, 180, 270]` `VariantSet`s with zero hardcoded block names and restores exact `Math.imul` `hashToFloat(wx, wy, wz)` UV rotation in `PRBMLoader.js`.
  - **Deterministic `isRandomOffset()` plant jitter**: preserved in Escape `tmplFlags` bit 2 (`0x04`) and restored via `Math.imul` in `PRBMLoader.js`.
  - **`hires-tile-size: 128`** default in `map.conf` (`ArrayTileModel.MAX_CAPACITY = 8,000,000`, dead `model.sort()` removed in `HiresModelManager.java`, chunk-local `16×16` iteration in `BlockRenderPass.java`, zero-allocation primitive `PRBMWriter.java`, `(tileSize / 32)^2` scaling in `--estimate` / `--benchmark-sample`). Recommended JVM heap: **`-Xmx8G+`** for `hires-tile-size: 128` multi-threaded CLI renders (or set `hires-tile-size: 64` on low-RAM / small-world setups).
  - Backwards compatible with upstream PRBM `v1` and `v2`.
- **`LowresFormat.REGISTRY`**: Pluggable lowres tile image format API mirroring `Compression.REGISTRY` (built-in pure-Java `bluemap:png`; addons register formats like lossless WebP).
- **`activity-mask` (`02-feat-activity-mask`)**: Standalone parallel `long[16]` region-bitmap precondition (`InhabitedTime`, POI/player activity) to render full 3D hires only around active areas.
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
java -jar bluemap-cli-compact.jar -c config --estimate --benchmark-sample 16
```

## Measured Benchmarks (Zero Geometry Culling, `zstd-6` + WebP, 8 Threads)

| World / Config | Files | Hires Logical (`KiB/32t`) | vs Old `v4` `32×32` | 4KB Disk Hires | vs Old `4K` | Render s |
|---|---:|---:|---:|---:|---:|---:|
| **`world-fixture` old `v4` `32×32`** | 1,024 | `6.86 MiB` (`6.86`) | — | `8.82 MiB` | — | 162 s |
| **`world-fixture` `v4-fast` `32×32`** (`-Xmx6g`) | 1,024 | `3.91 MiB` (`3.91`) | -43.0% (`1.75×`) | `5.66 MiB` | -35.8% (`1.56×`) | **96 s** |
| **`world-fixture` `v4-fast` `64×64`** (`-Xmx6g`) | 256 | `3.48 MiB` (`3.48`) | -49.3% (`1.97×`) | `3.99 MiB` | -54.8% (`2.21×`) | 101 s |
| **`world-fixture` `v4-fast` `128×128` lossless** | 64 | `5.30 MiB` (`5.30`) | -22.7% (`1.29×`) | `5.43 MiB` | -38.4% (`1.62×`) | 172 s |
| **`world-fixture` `v4-fast` `128×128` compact** | 64 | **`3.21 MiB` (`3.21`)** | **`-53.2%` (`2.14×`)** | **`3.33 MiB`** | **`-62.2%` (`2.65×`)** | 150 s |
| **`PCLS 1024×1024` `v4-fast` `128×128`** (`-Xmx8g`) | **49** | **`4.05 MiB` (`5.29`)** | — | **`4.16 MiB`** | — | **96 s** |
| **`PCLS 2000×2000` old `v4` `32×32`** | 4,096 | `38.80 MiB` (`9.70`) | — | `46.60 MiB` | — | 427 s |
| **`PCLS 2000×2000` `v4` `128×128` compact** | 256 | **`17.56 MiB` (`4.39`)** | **`-54.7%` (`2.21×`)** | **`18.08 MiB`** | **`-61.2%` (`2.58×`)** | 623 s* |

*\*`v4-fast` eliminates `testAo()` when `hires-client-ao: true` (`2.47% → 0.00%`), cuts `PRBMWriter` CPU by `-44.1%` (`2.72% → 1.52%`, `0.00%` alloc), reduces GC pauses by `-28.3%`, and cuts `128×128` `PCLS 1024×1024` render time from `119 s` (`-Xmx4g`) to **`96 s`** (`-Xmx8g`).*

*Pure-Java `bluemap-cli-compact.jar`: **7.2 MiB** (no `zstd-jni` or `webp-imageio` bundled). Self-contained single-file tiles (no external `templates.bin`, `Ctrl+C` crash-safe).*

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
