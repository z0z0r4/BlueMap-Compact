package de.bluecolored.bluemap.core.map;

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.map.mask.Mask;
import de.bluecolored.bluemap.core.storage.compression.Compression;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.util.Tristate;
import de.bluecolored.bluemap.core.world.World;
import de.bluecolored.bluemap.core.world.mca.MCAWorld;
import de.bluecolored.bluenbt.BlueNBT;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Multi-threaded, compact-bitmap precomputed Euclidean-dilated chunk activity mask:
 *   1. Chunk InhabitedTime >= minInhabitedTime
 *   2. poi/*.mca records with type minecraft:nether_portal or minecraft:lodestone
 *   3. Chunk block_entities without LootTable matching high-precision player-built types
 *
 * Each 32x32 chunk region is stored as a single long[16] (128 bytes/region), so even
 * 24M-chunk worlds use only a few MiB of RAM.
 */
public class ActivityMaskScanner {

    private static final Pattern REGION_FILE_PATTERN = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.mca$");

    public static final long[] PREVIEW_THRESHOLDS = {1200L, 6000L, 36000L, 72000L};
    public static final String[] PREVIEW_LABELS = {"1m", "5m", "30m", "1h"};
    public static final int[] PREVIEW_RADII = {64, 128, 256};

    public static final Set<String> PLAYER_POI_TYPES = Set.of(
            "minecraft:nether_portal",
            "minecraft:lodestone"
    );

    public static final Set<String> PLAYER_BLOCK_ENTITIES = Set.of(
            "minecraft:sign",
            "minecraft:hanging_sign",
            "minecraft:crafter",
            "minecraft:brewing_stand",
            "minecraft:beacon",
            "minecraft:enchanting_table",
            "minecraft:shulker_box",
            "minecraft:ender_chest",
            "minecraft:furnace",
            "minecraft:blast_furnace",
            "minecraft:smoker",
            "minecraft:comparator"
    );

    /**
     * Compact per-region bitmap: 32x32 = 1024 chunks stored in long[16] (128 B/region).
     */
    public static final class RegionBitmap {
        private final ConcurrentHashMap<Long, long[]> regions = new ConcurrentHashMap<>();

        private long[] getOrCreate(int rx, int rz) {
            long rk = chunkKey(rx, rz);
            long[] bits = regions.get(rk);
            if (bits == null) {
                bits = new long[16];
                long[] prev = regions.putIfAbsent(rk, bits);
                if (prev != null) bits = prev;
            }
            return bits;
        }

        public void set(int cx, int cz) {
            int rx = cx >> 5;
            int rz = cz >> 5;
            int lx = cx & 31;
            int lz = cz & 31;
            int idx = (lz << 5) | lx;
            int word = idx >>> 6;
            long mask = 1L << (idx & 63);
            long[] bits = getOrCreate(rx, rz);
            synchronized (bits) {
                bits[word] |= mask;
            }
        }

        /** Fast single-thread / local-array setter for per-region workers. */
        public static void setLocal(long[] bits, int lx, int lz) {
            int idx = (lz << 5) | lx;
            bits[idx >>> 6] |= (1L << (idx & 63));
        }

        public void orRegion(int rx, int rz, long[] localBits) {
            for (long w : localBits) {
                if (w != 0L) {
                    long[] dst = getOrCreate(rx, rz);
                    synchronized (dst) {
                        for (int i = 0; i < 16; i++) dst[i] |= localBits[i];
                    }
                    return;
                }
            }
        }

        public void mergeFrom(RegionBitmap other) {
            other.regions.forEach((rk, src) -> {
                long[] dst = regions.computeIfAbsent(rk, _ -> new long[16]);
                synchronized (dst) {
                    for (int i = 0; i < 16; i++) dst[i] |= src[i];
                }
            });
        }

        public boolean get(int cx, int cz) {
            long[] bits = regions.get(chunkKey(cx >> 5, cz >> 5));
            if (bits == null) return false;
            int idx = ((cz & 31) << 5) | (cx & 31);
            return (bits[idx >>> 6] & (1L << (idx & 63))) != 0L;
        }

        public long count() {
            long total = 0;
            for (long[] bits : regions.values()) {
                for (long w : bits) total += Long.bitCount(w);
            }
            return total;
        }

        public int regionCount() {
            return regions.size();
        }

        public boolean isEmpty() {
            for (long[] bits : regions.values()) {
                for (long w : bits) if (w != 0L) return false;
            }
            return true;
        }

        @FunctionalInterface
        public interface ChunkConsumer {
            void accept(int cx, int cz);
        }

        public void forEachChunk(ChunkConsumer consumer) {
            for (Map.Entry<Long, long[]> entry : regions.entrySet()) {
                long rk = entry.getKey();
                int rx = chunkX(rk);
                int rz = chunkZ(rk);
                long[] bits = entry.getValue();
                for (int w = 0; w < 16; w++) {
                    long word = bits[w];
                    while (word != 0L) {
                        int b = Long.numberOfTrailingZeros(word);
                        int idx = (w << 6) | b;
                        int lx = idx & 31;
                        int lz = idx >>> 5;
                        consumer.accept((rx << 5) + lx, (rz << 5) + lz);
                        word &= (word - 1L);
                    }
                }
            }
        }
    }

    /**
     * Single-pass multi-threshold scan report for CLI `--estimate` & `--benchmark-sample`.
     */
    public static final class ActivityScanReport {
        public final int regionCount;
        public final int totalDirRegionCount;
        public final long populatedChunkCount;
        public final long fullHiresTiles;
        public final long lowresTiles;
        public final long activeLowresTiles;
        public final double activeLowresFillRatio;
        public final long scanTimeMs;
        public final int threads;
        public final long minInhabitedTime;
        public final int radiusBlocks;
        public final long inhabitedSeeds;
        public final long poiSeeds;
        public final long playerBeSeeds;
        public final long totalSeedChunks;
        public final long activeHiresTiles;
        public final long[][] previewActiveTiles; // [thresholdIdx][radiusIdx]
        public final double[][] previewPct;        // [thresholdIdx][radiusIdx]
        private final RegionBitmap populatedHiresTiles;
        private final RegionBitmap activeHiresTileBitmap;

        public ActivityScanReport(
                int regionCount,
                int totalDirRegionCount,
                long populatedChunkCount,
                long fullHiresTiles,
                long lowresTiles,
                long activeLowresTiles,
                double activeLowresFillRatio,
                long scanTimeMs,
                int threads,
                long minInhabitedTime,
                int radiusBlocks,
                long inhabitedSeeds,
                long poiSeeds,
                long playerBeSeeds,
                long totalSeedChunks,
                long activeHiresTiles,
                long[][] previewActiveTiles,
                double[][] previewPct,
                RegionBitmap populatedHiresTiles,
                RegionBitmap activeHiresTileBitmap
        ) {
            this.regionCount = regionCount;
            this.totalDirRegionCount = totalDirRegionCount;
            this.populatedChunkCount = populatedChunkCount;
            this.fullHiresTiles = fullHiresTiles;
            this.lowresTiles = lowresTiles;
            this.activeLowresTiles = activeLowresTiles;
            this.activeLowresFillRatio = activeLowresFillRatio;
            this.scanTimeMs = scanTimeMs;
            this.threads = threads;
            this.minInhabitedTime = minInhabitedTime;
            this.radiusBlocks = radiusBlocks;
            this.inhabitedSeeds = inhabitedSeeds;
            this.poiSeeds = poiSeeds;
            this.playerBeSeeds = playerBeSeeds;
            this.totalSeedChunks = totalSeedChunks;
            this.activeHiresTiles = activeHiresTiles;
            this.previewActiveTiles = previewActiveTiles;
            this.previewPct = previewPct;
            this.populatedHiresTiles = populatedHiresTiles;
            this.activeHiresTileBitmap = activeHiresTileBitmap;
        }

        public List<Vector2i> sampleHiresTiles(int maxCount, boolean preferActive) {
            RegionBitmap source = (preferActive && activeHiresTiles > 0) ? activeHiresTileBitmap : populatedHiresTiles;
            List<Vector2i> all = new ArrayList<>((int) Math.min(source.count(), 1_000_000));
            source.forEachChunk((tx, tz) -> all.add(new Vector2i(tx, tz)));
            all.sort(Comparator.comparingInt(Vector2i::getX).thenComparingInt(Vector2i::getY));
            if (maxCount <= 0 || all.size() <= maxCount) return all;
            List<Vector2i> sampled = new ArrayList<>(maxCount);
            double step = (double) all.size() / (double) maxCount;
            for (int i = 0; i < maxCount; i++) {
                sampled.add(all.get(Math.min(all.size() - 1, (int) Math.floor(i * step))));
            }
            return sampled;
        }

        public List<Vector2i> sampleLowresCellTiles(Grid tileGrid, Grid lowresGrid, int maxLowresCells, int maxHiresTiles) {
            if (maxLowresCells <= 0 || maxHiresTiles <= 0 || populatedHiresTiles.isEmpty()) return List.of();
            Map<Long, List<Vector2i>> byLod1 = new java.util.TreeMap<>();
            populatedHiresTiles.forEachChunk((tx, tz) -> {
                int lx = lowresGrid.getCellX(tileGrid.getCellMinX(tx));
                int lz = lowresGrid.getCellY(tileGrid.getCellMinY(tz));
                long key = (((long) lx) << 32) | (lz & 0xFFFFFFFFL);
                byLod1.computeIfAbsent(key, k -> new ArrayList<>()).add(new Vector2i(tx, tz));
            });
            if (byLod1.isEmpty()) return List.of();
            List<List<Vector2i>> cells = new ArrayList<>(byLod1.values());
            cells.sort((a, b) -> Integer.compare(b.size(), a.size()));
            int pickCells = Math.min(maxLowresCells, cells.size());
            List<Vector2i> result = new ArrayList<>(Math.min(maxHiresTiles, pickCells * 16));
            double step = (double) cells.size() / (double) pickCells;
            for (int i = 0; i < pickCells && result.size() < maxHiresTiles; i++) {
                List<Vector2i> cell = cells.get(Math.min(cells.size() - 1, (int) Math.floor(i * step)));
                cell.sort(Comparator.comparingInt(Vector2i::getX).thenComparingInt(Vector2i::getY));
                for (Vector2i t : cell) {
                    if (result.size() >= maxHiresTiles) break;
                    result.add(t);
                }
            }
            return result;
        }
    }

    private final RegionBitmap seedBitmap;
    private final RegionBitmap activeBitmap;
    private final int seedCount;
    private final int activeCount;
    private final int radiusBlocks;

    public ActivityMaskScanner(Set<Long> seedChunks, Set<Long> activeChunks, int radiusBlocks) {
        this.seedBitmap = new RegionBitmap();
        this.activeBitmap = new RegionBitmap();
        for (long k : seedChunks) this.seedBitmap.set(chunkX(k), chunkZ(k));
        for (long k : activeChunks) this.activeBitmap.set(chunkX(k), chunkZ(k));
        this.seedCount = seedChunks.size();
        this.activeCount = activeChunks.size();
        this.radiusBlocks = radiusBlocks;
    }

    public ActivityMaskScanner(RegionBitmap seedBitmap, RegionBitmap activeBitmap, int radiusBlocks) {
        this.seedBitmap = seedBitmap;
        this.activeBitmap = activeBitmap;
        this.seedCount = (int) Math.min(Integer.MAX_VALUE, seedBitmap.count());
        this.activeCount = (int) Math.min(Integer.MAX_VALUE, activeBitmap.count());
        this.radiusBlocks = radiusBlocks;
    }

    public static long chunkKey(int cx, int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
    }

    public static int chunkX(long key) {
        return (int) (key >> 32);
    }

    public static int chunkZ(long key) {
        return (int) key;
    }

    public boolean isChunkSeed(int cx, int cz) {
        return seedBitmap.get(cx, cz);
    }

    public boolean isChunkActive(int cx, int cz) {
        return activeBitmap.get(cx, cz);
    }

    public boolean isTileActive(int tileX, int tileZ, Grid tileGrid, Grid chunkGrid) {
        int minX = tileGrid.getCellMinX(tileX, chunkGrid);
        int maxX = tileGrid.getCellMaxX(tileX, chunkGrid);
        int minZ = tileGrid.getCellMinY(tileZ, chunkGrid);
        int maxZ = tileGrid.getCellMaxY(tileZ, chunkGrid);
        for (int cx = minX; cx <= maxX; cx++) {
            for (int cz = minZ; cz <= maxZ; cz++) {
                if (activeBitmap.get(cx, cz)) return true;
            }
        }
        return false;
    }

    public int getSeedChunkCount() {
        return seedCount;
    }

    public int getActiveChunkCount() {
        return activeCount;
    }

    public int getRadiusBlocks() {
        return radiusBlocks;
    }

    /**
     * Dilate seed chunks using a true Euclidean disk of radiusBlocks (chunk center distance).
     */
    public static Set<Long> dilateEuclidean(Set<Long> seeds, int radiusBlocks) {
        if (radiusBlocks <= 0 || seeds.isEmpty()) return new HashSet<>(seeds);
        int rChunks = (radiusBlocks + 15) / 16;
        long rSq = (long) radiusBlocks * (long) radiusBlocks;
        Set<Long> dilated = new HashSet<>(seeds.size() * Math.max(4, rChunks * rChunks));

        for (long key : seeds) {
            int sx = chunkX(key);
            int sz = chunkZ(key);
            for (int dx = -rChunks; dx <= rChunks; dx++) {
                long bx = (long) dx * 16L;
                long bxSq = bx * bx;
                if (bxSq > rSq) continue;
                for (int dz = -rChunks; dz <= rChunks; dz++) {
                    long bz = (long) dz * 16L;
                    if (bxSq + bz * bz <= rSq) {
                        dilated.add(chunkKey(sx + dx, sz + dz));
                    }
                }
            }
        }
        return dilated;
    }

    /**
     * Dilate a compact RegionBitmap using a true Euclidean disk of radiusBlocks.
     */
    public static RegionBitmap dilateEuclidean(RegionBitmap seeds, int radiusBlocks) {
        RegionBitmap dilated = new RegionBitmap();
        if (seeds.isEmpty()) return dilated;
        if (radiusBlocks <= 0) {
            dilated.mergeFrom(seeds);
            return dilated;
        }
        int rChunks = (radiusBlocks + 15) / 16;
        long rSq = (long) radiusBlocks * (long) radiusBlocks;
        // Precompute disk offsets once
        List<int[]> offsets = new ArrayList<>();
        for (int dx = -rChunks; dx <= rChunks; dx++) {
            long bx = (long) dx * 16L;
            long bxSq = bx * bx;
            if (bxSq > rSq) continue;
            for (int dz = -rChunks; dz <= rChunks; dz++) {
                long bz = (long) dz * 16L;
                if (bxSq + bz * bz <= rSq) offsets.add(new int[]{dx, dz});
            }
        }
        seeds.forEachChunk((sx, sz) -> {
            for (int[] d : offsets) {
                dilated.set(sx + d[0], sz + d[1]);
            }
        });
        return dilated;
    }

    static boolean isRegionWithinExpandedMask(int rx, int rz, @Nullable Mask renderMask, int expandBlocks) {
        if (renderMask == null) return true;
        int e = Math.max(0, expandBlocks);
        long minX = (long) rx * 512L - e;
        long minZ = (long) rz * 512L - e;
        long maxX = (long) rx * 512L + 511L + e;
        long maxZ = (long) rz * 512L + 511L + e;
        return renderMask.test(
                (int) Math.max(Integer.MIN_VALUE, minX), Integer.MIN_VALUE, (int) Math.max(Integer.MIN_VALUE, minZ),
                (int) Math.min(Integer.MAX_VALUE, maxX), Integer.MAX_VALUE, (int) Math.min(Integer.MAX_VALUE, maxZ)
        ) != Tristate.FALSE;
    }

    private static List<Path> filterRegionFiles(List<Path> files, @Nullable Mask renderMask, int expandBlocks) {
        if (renderMask == null || files.isEmpty()) return files;
        List<Path> filtered = new ArrayList<>(files.size());
        for (Path p : files) {
            Matcher m = REGION_FILE_PATTERN.matcher(p.getFileName().toString());
            if (!m.matches()) continue;
            int rx = Integer.parseInt(m.group(1));
            int rz = Integer.parseInt(m.group(2));
            if (isRegionWithinExpandedMask(rx, rz, renderMask, expandBlocks)) {
                filtered.add(p);
            }
        }
        return filtered;
    }

    public static ActivityMaskScanner scan(World world, long minInhabitedTime, int radiusBlocks) {
        int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        return scan(world, null, minInhabitedTime, radiusBlocks, threads);
    }

    public static ActivityMaskScanner scan(World world, long minInhabitedTime, int radiusBlocks, int threadCount) {
        return scan(world, null, minInhabitedTime, radiusBlocks, threadCount);
    }

    public static ActivityMaskScanner scan(World world, @Nullable Mask renderMask, long minInhabitedTime, int radiusBlocks, int threadCount) {
        if (!(world instanceof MCAWorld mcaWorld)) {
            Logger.global.logWarning("Activity mask is only supported for MCA worlds; skipping.");
            return new ActivityMaskScanner(new RegionBitmap(), new RegionBitmap(), radiusBlocks);
        }

        long t0 = System.nanoTime();
        Path dimDir = mcaWorld.getDimensionFolder();
        int threads = Math.max(1, threadCount);
        int expandBlocks = Math.max(0, radiusBlocks);

        RegionBitmap seeds = new RegionBitmap();
        AtomicLong inhabCount = new AtomicLong();
        AtomicLong poiCount = new AtomicLong();
        AtomicLong beCount = new AtomicLong();
        int scannedRegions = 0;
        int totalDirRegions = 0;

        Path poiDir = dimDir.resolve("poi");
        if (Files.isDirectory(poiDir)) {
            List<Path> poiFiles = filterRegionFiles(listRegionFiles(poiDir), renderMask, expandBlocks);
            scanRegionFilesParallel(poiFiles, threads, (rx, rz, lx, lz, nbtData, blueNBT) -> {
                try (InputStream in = nbtData) {
                    Object parsed = blueNBT.read(in, Object.class);
                    if (hasPlayerPoi(parsed)) {
                        seeds.set(rx * 32 + lx, rz * 32 + lz);
                        poiCount.incrementAndGet();
                    }
                } catch (Exception ex) {
                    Logger.global.logDebug("ActivityMaskScanner skipped unreadable POI chunk: " + ex);
                }
            });
        }

        Path regionDir = dimDir.resolve("region");
        if (Files.isDirectory(regionDir)) {
            List<Path> allRegionFiles = listRegionFiles(regionDir);
            totalDirRegions = allRegionFiles.size();
            List<Path> rfiles = filterRegionFiles(allRegionFiles, renderMask, expandBlocks);
            scannedRegions = rfiles.size();
            scanRegionFilesParallel(rfiles, threads, (rx, rz, lx, lz, nbtData, blueNBT) -> {
                try (InputStream in = nbtData) {
                    Object parsed = blueNBT.read(in, Object.class);
                    if (!(parsed instanceof Map<?, ?> map)) return;
                    boolean hitInhab = false;
                    boolean hitBe = false;

                    Object itObj = map.get("InhabitedTime");
                    if (itObj instanceof Number n && n.longValue() >= minInhabitedTime) {
                        hitInhab = true;
                        inhabCount.incrementAndGet();
                    }
                    Object beObj = map.get("block_entities");
                    if (beObj instanceof List<?> beList && hasPlayerBlockEntity(beList)) {
                        hitBe = true;
                        beCount.incrementAndGet();
                    }
                    if (hitInhab || hitBe) {
                        seeds.set(rx * 32 + lx, rz * 32 + lz);
                    }
                } catch (Exception ex) {
                    Logger.global.logDebug("ActivityMaskScanner skipped unreadable region chunk: " + ex);
                }
            });
        }

        RegionBitmap active = dilateEuclidean(seeds, radiusBlocks);
        long dtMs = (System.nanoTime() - t0) / 1_000_000L;
        Logger.global.logInfo(String.format(
                "ActivityMaskScanner: %d seed chunks (inhabited=%d, poi=%d, player_be=%d) -> %d active chunks (R=%d), scanned %d / %d regions in %d ms (%d threads)",
                seeds.count(), inhabCount.get(), poiCount.get(), beCount.get(), active.count(), radiusBlocks, scannedRegions, totalDirRegions, dtMs, threads
        ));
        return new ActivityMaskScanner(seeds, active, radiusBlocks);
    }

    /**
     * Single-pass multi-threshold scan used by `--estimate` and `--benchmark-sample`.
     * Uses compact long[16] per-region bitmaps and parallel region scanning.
     */
    public static ActivityScanReport scanForEstimate(
            World world,
            Grid tileGrid,
            Grid chunkGrid,
            @Nullable Mask renderMask,
            int lowresTileSize,
            int lodCount,
            int lodFactor,
            long minInhabitedTime,
            int radiusBlocks,
            int threadCount
    ) {
        int threads = Math.max(1, threadCount);
        if (!(world instanceof MCAWorld mcaWorld)) {
            Logger.global.logWarning("Estimate scan is only supported for MCA worlds.");
            return new ActivityScanReport(
                    0, 0, 0, 0, 0, 0, 0.0, 0, threads, minInhabitedTime, radiusBlocks,
                    0, 0, 0, 0, 0,
                    new long[PREVIEW_THRESHOLDS.length][PREVIEW_RADII.length],
                    new double[PREVIEW_THRESHOLDS.length][PREVIEW_RADII.length],
                    new RegionBitmap(), new RegionBitmap()
            );
        }

        Path dimDir = mcaWorld.getDimensionFolder();
        return scanForEstimate(dimDir, tileGrid, chunkGrid, renderMask, lowresTileSize, lodCount, lodFactor, minInhabitedTime, radiusBlocks, threadCount);
    }

    public static ActivityScanReport scanForEstimate(
            Path dimDir,
            Grid tileGrid,
            Grid chunkGrid,
            @Nullable Mask renderMask,
            int lowresTileSize,
            int lodCount,
            int lodFactor,
            long minInhabitedTime,
            int radiusBlocks,
            int threadCount
    ) {
        int threads = Math.max(1, threadCount);
        long t0 = System.nanoTime();

        RegionBitmap populated = new RegionBitmap();
        RegionBitmap poiSeeds = new RegionBitmap();
        RegionBitmap beSeeds = new RegionBitmap();
        RegionBitmap inhabConfig = new RegionBitmap();
        RegionBitmap[] inhabPrev = new RegionBitmap[PREVIEW_THRESHOLDS.length];
        for (int i = 0; i < inhabPrev.length; i++) inhabPrev[i] = new RegionBitmap();

        AtomicLong totalDirRegions = new AtomicLong();
        AtomicLong scannedRegions = new AtomicLong();
        AtomicLong inhabCount = new AtomicLong();
        AtomicLong poiCount = new AtomicLong();
        AtomicLong beCount = new AtomicLong();

        int expandBlocks = Math.max(0, radiusBlocks);
        for (int r : PREVIEW_RADII) {
            if (r > expandBlocks) expandBlocks = r;
        }

        // 1. Scan poi/*.mca in parallel (pre-filtered by expanded renderMask)
        Path poiDir = dimDir.resolve("poi");
        if (Files.isDirectory(poiDir)) {
            List<Path> poiFiles = filterRegionFiles(listRegionFiles(poiDir), renderMask, expandBlocks);
            scanRegionFilesParallel(poiFiles, threads, (rx, rz, lx, lz, nbtData, blueNBT) -> {
                try (InputStream in = nbtData) {
                    Object parsed = blueNBT.read(in, Object.class);
                    if (hasPlayerPoi(parsed)) {
                        poiSeeds.set(rx * 32 + lx, rz * 32 + lz);
                        poiCount.incrementAndGet();
                    }
                } catch (Exception ex) {
                    Logger.global.logDebug("Estimate POI skip: " + ex);
                }
            });
        }

        // 2. Scan region/*.mca in parallel (single pass captures populated + config + 4 preview thresholds)
        Path regionDir = dimDir.resolve("region");
        if (Files.isDirectory(regionDir)) {
            List<Path> allRegionFiles = listRegionFiles(regionDir);
            totalDirRegions.set(allRegionFiles.size());
            List<Path> rfiles = filterRegionFiles(allRegionFiles, renderMask, expandBlocks);
            if (renderMask == null) {
                scannedRegions.set(allRegionFiles.size());
            } else {
                long maskRegions = 0;
                for (Path p : allRegionFiles) {
                    Matcher m = REGION_FILE_PATTERN.matcher(p.getFileName().toString());
                    if (!m.matches()) continue;
                    int rx = Integer.parseInt(m.group(1));
                    int rz = Integer.parseInt(m.group(2));
                    if (isRegionWithinExpandedMask(rx, rz, renderMask, 0)) maskRegions++;
                }
                scannedRegions.set(maskRegions);
            }
            scanRegionFilesParallel(rfiles, threads, (rx, rz, lx, lz, nbtData, blueNBT) -> {
                int cx = rx * 32 + lx;
                int cz = rz * 32 + lz;
                try (InputStream in = nbtData) {
                    Object parsed = blueNBT.read(in, Object.class);
                    if (!(parsed instanceof Map<?, ?> map)) return;

                    populated.set(cx, cz);

                    Object itObj = map.get("InhabitedTime");
                    if (itObj instanceof Number n) {
                        long it = n.longValue();
                        if (it >= minInhabitedTime) {
                            inhabConfig.set(cx, cz);
                            inhabCount.incrementAndGet();
                        }
                        for (int i = 0; i < PREVIEW_THRESHOLDS.length; i++) {
                            if (it >= PREVIEW_THRESHOLDS[i]) {
                                inhabPrev[i].set(cx, cz);
                            }
                        }
                    }

                    Object beObj = map.get("block_entities");
                    if (beObj instanceof List<?> beList && hasPlayerBlockEntity(beList)) {
                        beSeeds.set(cx, cz);
                        beCount.incrementAndGet();
                    }
                } catch (Exception ex) {
                    Logger.global.logDebug("Estimate region skip: " + ex);
                }
            });
        }

        // Convert populated chunks -> full hires tile bitmap (respecting renderMask) and lowres tile counts
        RegionBitmap populatedHiresTiles = new RegionBitmap();
        Grid lowresGrid = new Grid(lowresTileSize);
        RegionBitmap[] lowresBitmaps = new RegionBitmap[Math.max(0, lodCount)];
        for (int l = 0; l < lowresBitmaps.length; l++) lowresBitmaps[l] = new RegionBitmap();

        long[] popChunkCounter = {0};
        populated.forEachChunk((cx, cz) -> {
            if (renderMask != null) {
                int bMinX = cx * 16;
                int bMinZ = cz * 16;
                if (renderMask.test(bMinX, Integer.MIN_VALUE, bMinZ, bMinX + 15, Integer.MAX_VALUE, bMinZ + 15) == de.bluecolored.bluemap.core.util.Tristate.FALSE) {
                    return;
                }
            }
            popChunkCounter[0]++;
            int txMin = chunkGrid.getCellMinX(cx, tileGrid);
            int txMax = chunkGrid.getCellMaxX(cx, tileGrid);
            int tzMin = chunkGrid.getCellMinY(cz, tileGrid);
            int tzMax = chunkGrid.getCellMaxY(cz, tileGrid);
            for (int tx = txMin; tx <= txMax; tx++) {
                for (int tz = tzMin; tz <= tzMax; tz++) {
                    populatedHiresTiles.set(tx, tz);
                }
            }
            if (lowresBitmaps.length > 0) {
                int bx = cx * 16;
                int bz = cz * 16;
                int ltx = lowresGrid.getCellX(bx);
                int ltz = lowresGrid.getCellY(bz);
                int px = Math.floorMod(bx, lowresTileSize);
                int pz = Math.floorMod(bz, lowresTileSize);
                lowresBitmaps[0].set(ltx, ltz);
                if (px == 0) lowresBitmaps[0].set(ltx - 1, ltz);
                if (pz == 0) lowresBitmaps[0].set(ltx, ltz - 1);
                if (px == 0 && pz == 0) lowresBitmaps[0].set(ltx - 1, ltz - 1);
                for (int l = 1; l < lowresBitmaps.length; l++) {
                    ltx = Math.floorDiv(ltx, lodFactor);
                    ltz = Math.floorDiv(ltz, lodFactor);
                    lowresBitmaps[l].set(ltx, ltz);
                }
            }
        });

        long fullHiresTiles = populatedHiresTiles.count();
        long lowresTilesTotal = 0;
        for (RegionBitmap lb : lowresBitmaps) lowresTilesTotal += lb.count();

        // Configured seeds & active hires tiles
        RegionBitmap configSeeds = new RegionBitmap();
        configSeeds.mergeFrom(inhabConfig);
        configSeeds.mergeFrom(poiSeeds);
        configSeeds.mergeFrom(beSeeds);
        long totalSeedChunks = configSeeds.count();

        RegionBitmap activeConfigChunks = dilateEuclidean(configSeeds, radiusBlocks);
        RegionBitmap activeConfigTiles = intersectToHiresTiles(activeConfigChunks, populatedHiresTiles, tileGrid, chunkGrid);
        long activeHiresTiles = activeConfigTiles.count();

        // Active-only lowres tiles (LOD 1..lodCount) & fill ratio for fill=false clean-void estimates
        RegionBitmap[] activeLowresBitmaps = new RegionBitmap[lowresBitmaps.length];
        for (int l = 0; l < activeLowresBitmaps.length; l++) activeLowresBitmaps[l] = new RegionBitmap();
        long[] activeChunkInTiles = {0};
        if (activeLowresBitmaps.length > 0 && !activeConfigTiles.isEmpty()) {
            populated.forEachChunk((cx, cz) -> {
                if (renderMask != null) {
                    int bMinX = cx * 16;
                    int bMinZ = cz * 16;
                    if (renderMask.test(bMinX, Integer.MIN_VALUE, bMinZ, bMinX + 15, Integer.MAX_VALUE, bMinZ + 15) == de.bluecolored.bluemap.core.util.Tristate.FALSE) {
                        return;
                    }
                }
                int txMin = chunkGrid.getCellMinX(cx, tileGrid);
                int txMax = chunkGrid.getCellMaxX(cx, tileGrid);
                int tzMin = chunkGrid.getCellMinY(cz, tileGrid);
                int tzMax = chunkGrid.getCellMaxY(cz, tileGrid);
                boolean touchesActive = false;
                outer:
                for (int tx = txMin; tx <= txMax; tx++) {
                    for (int tz = tzMin; tz <= tzMax; tz++) {
                        if (activeConfigTiles.get(tx, tz)) {
                            touchesActive = true;
                            break outer;
                        }
                    }
                }
                if (!touchesActive) return;
                activeChunkInTiles[0]++;
                int bx = cx * 16;
                int bz = cz * 16;
                int ltx = lowresGrid.getCellX(bx);
                int ltz = lowresGrid.getCellY(bz);
                int px = Math.floorMod(bx, lowresTileSize);
                int pz = Math.floorMod(bz, lowresTileSize);
                activeLowresBitmaps[0].set(ltx, ltz);
                if (px == 0) activeLowresBitmaps[0].set(ltx - 1, ltz);
                if (pz == 0) activeLowresBitmaps[0].set(ltx, ltz - 1);
                if (px == 0 && pz == 0) activeLowresBitmaps[0].set(ltx - 1, ltz - 1);
                for (int l = 1; l < activeLowresBitmaps.length; l++) {
                    ltx = Math.floorDiv(ltx, lodFactor);
                    ltz = Math.floorDiv(ltz, lodFactor);
                    activeLowresBitmaps[l].set(ltx, ltz);
                }
            });
        }
        long activeLowresTilesTotal = 0;
        for (RegionBitmap lb : activeLowresBitmaps) activeLowresTilesTotal += lb.count();
        double activeLowresFillRatio = 1.0;
        if (lowresTilesTotal > 0 && activeLowresTilesTotal > 0 && popChunkCounter[0] > 0) {
            double avgFullPerLod = (double) popChunkCounter[0] / (double) lowresTilesTotal;
            double avgActivePerLod = (double) activeChunkInTiles[0] / (double) activeLowresTilesTotal;
            if (avgFullPerLod > 0.0) {
                activeLowresFillRatio = Math.max(0.05, Math.min(1.0, avgActivePerLod / avgFullPerLod));
            }
        } else if (activeLowresTilesTotal == 0) {
            activeLowresFillRatio = 0.0;
        }

        // Multi-threshold preview matrix: [4 thresholds][3 radii]
        long[][] prevActive = new long[PREVIEW_THRESHOLDS.length][PREVIEW_RADII.length];
        double[][] prevPct = new double[PREVIEW_THRESHOLDS.length][PREVIEW_RADII.length];
        for (int ti = 0; ti < PREVIEW_THRESHOLDS.length; ti++) {
            RegionBitmap tSeeds = new RegionBitmap();
            tSeeds.mergeFrom(inhabPrev[ti]);
            tSeeds.mergeFrom(poiSeeds);
            tSeeds.mergeFrom(beSeeds);
            for (int ri = 0; ri < PREVIEW_RADII.length; ri++) {
                RegionBitmap dil = dilateEuclidean(tSeeds, PREVIEW_RADII[ri]);
                long cnt = intersectToHiresTiles(dil, populatedHiresTiles, tileGrid, chunkGrid).count();
                prevActive[ti][ri] = cnt;
                prevPct[ti][ri] = fullHiresTiles > 0 ? (100.0 * cnt / fullHiresTiles) : 0.0;
            }
        }

        long dtMs = (System.nanoTime() - t0) / 1_000_000L;
        return new ActivityScanReport(
                (int) scannedRegions.get(),
                (int) totalDirRegions.get(),
                popChunkCounter[0],
                fullHiresTiles,
                lowresTilesTotal,
                activeLowresTilesTotal,
                activeLowresFillRatio,
                dtMs,
                threads,
                minInhabitedTime,
                radiusBlocks,
                inhabCount.get(),
                poiCount.get(),
                beCount.get(),
                totalSeedChunks,
                activeHiresTiles,
                prevActive,
                prevPct,
                populatedHiresTiles,
                activeConfigTiles
        );
    }

    private static RegionBitmap intersectToHiresTiles(
            RegionBitmap activeChunks,
            RegionBitmap populatedHiresTiles,
            Grid tileGrid,
            Grid chunkGrid
    ) {
        RegionBitmap tiles = new RegionBitmap();
        if (activeChunks.isEmpty() || populatedHiresTiles.isEmpty()) return tiles;
        populatedHiresTiles.forEachChunk((tx, tz) -> {
            int minX = tileGrid.getCellMinX(tx, chunkGrid);
            int maxX = tileGrid.getCellMaxX(tx, chunkGrid);
            int minZ = tileGrid.getCellMinY(tz, chunkGrid);
            int maxZ = tileGrid.getCellMaxY(tz, chunkGrid);
            for (int cx = minX; cx <= maxX; cx++) {
                for (int cz = minZ; cz <= maxZ; cz++) {
                    if (activeChunks.get(cx, cz)) {
                        tiles.set(tx, tz);
                        return;
                    }
                }
            }
        });
        return tiles;
    }

    static boolean hasPlayerPoi(Object parsed) {
        if (!(parsed instanceof Map<?, ?> root)) return false;
        Object sectionsObj = root.get("sections");
        if (sectionsObj == null) sectionsObj = root.get("Sections");
        if (!(sectionsObj instanceof Map<?, ?> sections)) return false;
        for (Object secVal : sections.values()) {
            if (!(secVal instanceof Map<?, ?> sec)) continue;
            Object recordsObj = sec.get("records");
            if (recordsObj == null) recordsObj = sec.get("Records");
            if (!(recordsObj instanceof List<?> records)) continue;
            for (Object recObj : records) {
                if (!(recObj instanceof Map<?, ?> rec)) continue;
                Object typeObj = rec.get("type");
                if (typeObj instanceof String s && PLAYER_POI_TYPES.contains(s)) return true;
            }
        }
        return false;
    }

    static boolean hasPlayerBlockEntity(List<?> beList) {
        for (Object item : beList) {
            if (!(item instanceof Map<?, ?> be)) continue;
            if (be.containsKey("LootTable")) continue;
            Object idObj = be.get("id");
            if (idObj instanceof String id && PLAYER_BLOCK_ENTITIES.contains(id)) return true;
        }
        return false;
    }

    @FunctionalInterface
    private interface ChunkConsumer {
        void accept(int rx, int rz, int lx, int lz, InputStream nbtStream, BlueNBT blueNBT) throws IOException;
    }

    private static List<Path> listRegionFiles(Path dir) {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(p -> {
                if (REGION_FILE_PATTERN.matcher(p.getFileName().toString()).matches()) {
                    out.add(p);
                }
            });
        } catch (IOException ex) {
            Logger.global.logWarning("ActivityMaskScanner: failed listing " + dir + ": " + ex.getMessage());
        }
        out.sort(Comparator.comparing(Path::toString));
        return out;
    }

    private static void scanRegionDirParallel(Path dir, int threads, ChunkConsumer consumer) {
        scanRegionFilesParallel(listRegionFiles(dir), threads, consumer);
    }

    private static void scanRegionFilesParallel(List<Path> files, int threads, ChunkConsumer consumer) {
        if (files.isEmpty()) return;
        if (threads <= 1 || files.size() == 1) {
            BlueNBT nbt = new BlueNBT();
            for (Path p : files) scanSingleRegionFile(p, nbt, consumer);
            return;
        }
        int poolSize = Math.min(threads, files.size());
        ExecutorService pool = Executors.newFixedThreadPool(poolSize);
        ThreadLocal<BlueNBT> nbtLocal = ThreadLocal.withInitial(BlueNBT::new);
        try {
            List<Future<?>> futures = new ArrayList<>(files.size());
            for (Path p : files) {
                futures.add(pool.submit(() -> scanSingleRegionFile(p, nbtLocal.get(), consumer)));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (ExecutionException ex) {
                    Logger.global.logDebug("ActivityMaskScanner region task error: " + ex.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void scanSingleRegionFile(Path path, BlueNBT blueNBT, ChunkConsumer consumer) {
        Matcher m = REGION_FILE_PATTERN.matcher(path.getFileName().toString());
        if (!m.matches()) return;
        int rx = Integer.parseInt(m.group(1));
        int rz = Integer.parseInt(m.group(2));
        try (RandomAccessFile raf = new RandomAccessFile(path.toFile(), "r")) {
            if (raf.length() < 8192) return;
            byte[] header = new byte[4096];
            raf.readFully(header);
            for (int i = 0; i < 1024; i++) {
                int o = i * 4;
                int sectorOffset = ((header[o] & 0xFF) << 16) | ((header[o + 1] & 0xFF) << 8) | (header[o + 2] & 0xFF);
                int sectorCount = header[o + 3] & 0xFF;
                if (sectorOffset == 0 || sectorCount == 0) continue;
                long byteOffset = (long) sectorOffset * 4096L;
                if (byteOffset + 5 > raf.length()) continue;
                raf.seek(byteOffset);
                int len = raf.readInt();
                int compType = raf.readUnsignedByte();
                if (len <= 1 || byteOffset + 4 + len > raf.length()) continue;
                byte[] compressed = new byte[len - 1];
                raf.readFully(compressed);
                Compression comp = switch (compType) {
                    case 1 -> Compression.GZIP;
                    case 2 -> Compression.DEFLATE;
                    case 3 -> Compression.NONE;
                    case 4 -> Compression.LZ4;
                    default -> null;
                };
                if (comp == null) continue;
                int lx = i & 31;
                int lz = i >> 5;
                try (InputStream decompressed = comp.decompress(new ByteArrayInputStream(compressed))) {
                    consumer.accept(rx, rz, lx, lz, decompressed, blueNBT);
                }
            }
        } catch (EOFException ignore) {
        } catch (IOException ex) {
            Logger.global.logDebug("ActivityMaskScanner: failed reading " + path + ": " + ex.getMessage());
        }
    }

}
