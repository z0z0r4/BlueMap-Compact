# BlueMap-Compact

> Fork of [BlueMap-Minecraft/BlueMap](https://github.com/BlueMap-Minecraft/BlueMap) adding a pluggable **`HiresFormat.REGISTRY`** with **`BMT v1`** (compact voxel-column + folded `sig_dict` + 1-block border halo AO, **while keeping upstream `PRBM v1` 100% untouched!**), pluggable lowres image formats (`LowresFormat.REGISTRY`), optional activity-based hires culling, and a live network telemetry meter (`Stats.js`).

## Key Changes (Zero New Core Dependencies, Zero Geometry Culling)

- **`HiresFormat.REGISTRY`** (mirrors `Compression.REGISTRY` and `LowresFormat.REGISTRY`, configured via `hires-format` in `storages/file.conf`):
  - **`bluemap:bmt`** (default, `.bmt`): **BMT v1** self-contained Voxel-Column + Folded `sig_dict` 3D tile format (`BMTWriter.java` + `BMTLoader.js`, magic `BMT\x01`).
    - Occupied voxels sorted in `(bz, bx, by)` column order — `(bx, by, bz)` encoded **once per voxel**.
    - Per-tile folded `sig_dict` packs Class-A `(dir, uvId, diagFlip, randYRot4, mat, hasTint)` + Escape `(tid, hasTint)` + exact Java **1-bit `isOccluder`** flag.
    - **1-block outer border halo occluders** (`halo_occluders`): seamless cross-border client-side AO shadows across tile seams (`< 1%` overhead).
    - Zero-allocation primitive-array `BMTWriter`, skips server `testAo()`, chunk-local `16×16` `BlockRenderPass`, deterministic `Math.imul` `VariantSet` Y-rot unbaking & `0x10` plant jitter.
  - **`bluemap:prbm`** (`.prbm`): **100% verbatim upstream BlueMap `PRBM v1`** (`PRBMWriter.java` & `PRBMLoader.js` match official BlueMap `v5.5` line-for-line; even an unmodified official BlueMap webapp can load rendered `.prbm` tiles!).
- **`hires-tile-size: 128`** default in `map.conf` (`ArrayTileModel.MAX_CAPACITY = 8,000,000`, `(tileSize / 32)^2` scaling in `--estimate` / `--benchmark-sample`). Recommended JVM heap: **`-Xmx8G+`** for `hires-tile-size: 128` multi-threaded CLI renders (or set `hires-tile-size: 64` on low-RAM / small-world setups).
- **`LowresFormat.REGISTRY`**: Pluggable lowres tile image format API mirroring `Compression.REGISTRY` (built-in pure-Java `bluemap:png`; addons register formats like lossless WebP).
- **`activity-mask` (`02-feat-activity-mask`)**: Standalone parallel `long[16]` region-bitmap precondition (`InhabitedTime`, POI/player activity) to render full 3D hires only around active areas.
- **`lowres-fill-masked` (`03-feat-lowres-fill-masked`)**: Optional fast top-only 2D lowres fill for masked-out tiles so the entire world remains navigable in flat/lowres view.
- **`Stats.js` `NET` panel**: Live `KB/s` and total wire bytes counter in the webapp debug panel.

## Reverse Proxy Config (Serving `.bmt.zst` / `.prbm.zst`)

Built-in webserver handles both `.bmt` and `.prbm` automatically. For external Nginx:
```nginx
location ~* ^/maps/[^/]+/tiles/0/.*\.(bmt|prbm)$ {
    add_header Content-Encoding zstd;
    default_type application/octet-stream;
    try_files $uri.zst $uri =204;
}
```
And for Caddy:
```caddyfile
@hires path_regexp hires ^/maps/[^/]+/tiles/0/.*\.(bmt|prbm)$
handle @hires {
    rewrite * {path}.zst
    header Content-Encoding zstd
    header Content-Type application/octet-stream
    file_server
}
```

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

| World / Config | `hires-format` | Files | Hires Logical (`KiB/32t`) | 4KB Disk Hires | Render s |
|---|---|---:|---:|---:|---:|
| **`world-fixture` `128×128` (upstream)** | `bluemap:prbm` (`PRBM v1`) | 64 | `49.67 MiB` (`49.67`) | `49.80 MiB` | 173 s |
| **`world-fixture` `128×128` (+ halo)** | **`bluemap:bmt` (`BMT v1`)** | 64 | **`3.24 MiB` (`3.24`, `15.33×`!)** | **`3.38 MiB` (`-93.2%`)** | **173 s** |
| **`PCLS 1024×1024` `128×128` (`-Xmx8g`)** | **`bluemap:bmt` (`BMT v1`)** | **49** | **`4.10 MiB` (`5.35`)** | **`4.19 MiB`** | **98 s** |

*1-block outer border halo AO overhead: **`+1.13%`** (`world-fixture`, `828/tile`) / **`+1.15%`** (`PCLS`, `1,261/tile`). Pure-Java `bluemap-cli-compact.jar`: **7.2 MiB** (no `zstd-jni` or `webp-imageio` bundled).*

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
