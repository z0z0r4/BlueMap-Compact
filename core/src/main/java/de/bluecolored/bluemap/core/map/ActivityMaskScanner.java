package de.bluecolored.bluemap.core.map;

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.map.mask.ActivityMask;
import de.bluecolored.bluemap.core.map.mask.Mask;
import de.bluecolored.bluemap.core.storage.ItemStorage;
import de.bluecolored.bluemap.core.storage.compression.CompressedInputStream;
import de.bluecolored.bluemap.core.storage.compression.Compression;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.util.Tristate;
import de.bluecolored.bluemap.core.world.World;
import de.bluecolored.bluemap.core.world.mca.MCAWorld;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Multi-threaded, compact-bitmap precomputed Euclidean-dilated chunk activity mask:
 *   1. Chunk InhabitedTime >= minInhabitedTime
 *   2. poi/*.mca records with type minecraft:nether_portal or minecraft:lodestone
 *   3. Chunk block_entities without LootTable matching high-precision player-built types
 *
 * Uses whole-region sequential I/O, per-worker reusable zlib Inflater, zero-allocation streaming
 * binary NBT field skipping, and incremental per-region seed caching in rstate/activity-seeds.dat.
 */
public class ActivityMaskScanner {

    private static final Pattern REGION_FILE_PATTERN = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.mca$");
    private static final byte SEED_CACHE_MAGIC_0 = 'A';
    private static final byte SEED_CACHE_MAGIC_1 = 'S';
    private static final byte SEED_CACHE_VERSION = 1;
    private static final long RACILY_CLEAN_WINDOW_MS = 2_000L;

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

    private static final byte[][] PLAYER_POI_UTF8 = PLAYER_POI_TYPES.stream()
            .map(s -> s.getBytes(StandardCharsets.UTF_8))
            .toArray(byte[][]::new);

    private static final byte[][] PLAYER_BE_UTF8 = PLAYER_BLOCK_ENTITIES.stream()
            .map(s -> s.getBytes(StandardCharsets.UTF_8))
            .toArray(byte[][]::new);

    @FunctionalInterface
    public interface ProgressListener {
        void onProgress(int completedRegions, int totalRegions);
    }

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

        public RegionBitmap getPopulatedHiresTiles() {
            return populatedHiresTiles;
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

    static final class CachedRegionSeeds {
        final int rx, rz;
        final long regMtimeMs, regSize;
        final long poiMtimeMs, poiSize;
        final int inhabHits, poiHits, beHits;
        final long[] seedBits; // length 16

        CachedRegionSeeds(
                int rx, int rz,
                long regMtimeMs, long regSize,
                long poiMtimeMs, long poiSize,
                int inhabHits, int poiHits, int beHits,
                long[] seedBits
        ) {
            this.rx = rx;
            this.rz = rz;
            this.regMtimeMs = regMtimeMs;
            this.regSize = regSize;
            this.poiMtimeMs = poiMtimeMs;
            this.poiSize = poiSize;
            this.inhabHits = inhabHits;
            this.poiHits = poiHits;
            this.beHits = beHits;
            this.seedBits = seedBits;
        }

        boolean matches(long rMtime, long rSize, long pMtime, long pSize, long nowMs) {
            if (this.regMtimeMs != rMtime || this.regSize != rSize) return false;
            if (this.poiMtimeMs != pMtime || this.poiSize != pSize) return false;
            if (rMtime > 0 && nowMs - rMtime < RACILY_CLEAN_WINDOW_MS) return false;
            if (pMtime > 0 && nowMs - pMtime < RACILY_CLEAN_WINDOW_MS) return false;
            return true;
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

    @FunctionalInterface
    public interface SeedCacheResolver {
        @Nullable ItemStorage resolve(String cacheFileName);
    }

    public RegionBitmap getSeedBitmap() {
        return seedBitmap;
    }

    public RegionBitmap getActiveBitmap() {
        return activeBitmap;
    }

    /**
     * Binds all {@link ActivityMask} instances in a single {@code .mca} pass (reusing {@code rstate/activity-seeds*.dat}
     * caches per unique {@code minInhabitedTime} threshold). When {@code readOnlyCache} is true (e.g. {@code --dry-run}),
     * existing caches are read but never modified on disk.
     */
    public static void bindActivityMasks(
            World world,
            @Nullable Mask scanBoundsMask,
            List<ActivityMask> masks,
            int threadCount,
            @Nullable SeedCacheResolver cacheResolver,
            boolean readOnlyCache,
            @Nullable ProgressListener progressListener
    ) {
        if (masks.isEmpty()) return;
        if (!(world instanceof MCAWorld mcaWorld)) {
            Logger.global.logWarning("Activity mask is only supported for MCA worlds; skipping.");
            for (ActivityMask m : masks) m.bind(new RegionBitmap());
            return;
        }
        bindActivityMasks(mcaWorld.getDimensionFolder(), scanBoundsMask, masks, threadCount, cacheResolver, readOnlyCache, progressListener);
    }

    public static void bindActivityMasks(
            Path dimDir,
            @Nullable Mask scanBoundsMask,
            List<ActivityMask> masks,
            int threadCount,
            @Nullable SeedCacheResolver cacheResolver,
            boolean readOnlyCache,
            @Nullable ProgressListener progressListener
    ) {
        if (masks.isEmpty()) return;

        // Group masks by unique minInhabitedTime (preserving insertion order so first uses activity-seeds.dat!)
        Map<Long, List<ActivityMask>> byThreshold = new java.util.LinkedHashMap<>();
        int maxRadius = 0;
        for (ActivityMask m : masks) {
            byThreshold.computeIfAbsent(m.getMinInhabitedTime(), _ -> new ArrayList<>()).add(m);
            if (m.getRadius() > maxRadius) maxRadius = m.getRadius();
        }

        if (byThreshold.size() == 1) {
            Map.Entry<Long, List<ActivityMask>> entry = byThreshold.entrySet().iterator().next();
            long threshold = entry.getKey();
            List<ActivityMask> group = entry.getValue();
            ItemStorage cache = cacheResolver != null ? cacheResolver.resolve("activity-seeds.dat") : null;
            ActivityMaskScanner scanned = scanDirInternal(
                    dimDir, scanBoundsMask, threshold, maxRadius, threadCount, cache, readOnlyCache, progressListener
            );
            RegionBitmap seeds = scanned.getSeedBitmap();
            Map<Integer, RegionBitmap> dilatedByRadius = new HashMap<>();
            dilatedByRadius.put(maxRadius, scanned.getActiveBitmap());
            for (ActivityMask m : group) {
                RegionBitmap active = dilatedByRadius.computeIfAbsent(
                        m.getRadius(), r -> dilateEuclidean(seeds, r)
                );
                m.bind(active);
            }
            return;
        }

        // Multiple distinct minInhabitedTime thresholds: scan each unique threshold (typically 2) sharing progress
        int idx = 0;
        int numGroups = byThreshold.size();
        for (Map.Entry<Long, List<ActivityMask>> entry : byThreshold.entrySet()) {
            long threshold = entry.getKey();
            List<ActivityMask> group = entry.getValue();
            int groupMaxRadius = 0;
            for (ActivityMask m : group) {
                if (m.getRadius() > groupMaxRadius) groupMaxRadius = m.getRadius();
            }
            String cacheName = (idx == 0) ? "activity-seeds.dat" : ("activity-seeds-" + threshold + ".dat");
            ItemStorage cache = cacheResolver != null ? cacheResolver.resolve(cacheName) : null;
            final int gIdx = idx;
            ProgressListener subProgress = progressListener == null ? null : (done, total) ->
                    progressListener.onProgress(gIdx * total + done, numGroups * Math.max(1, total));
            ActivityMaskScanner scanned = scanDirInternal(
                    dimDir, scanBoundsMask, threshold, groupMaxRadius, threadCount, cache, readOnlyCache, subProgress
            );
            RegionBitmap seeds = scanned.getSeedBitmap();
            Map<Integer, RegionBitmap> dilatedByRadius = new HashMap<>();
            dilatedByRadius.put(groupMaxRadius, scanned.getActiveBitmap());
            for (ActivityMask m : group) {
                RegionBitmap active = dilatedByRadius.computeIfAbsent(
                        m.getRadius(), r -> dilateEuclidean(seeds, r)
                );
                m.bind(active);
            }
            idx++;
        }
    }

    public static ActivityMaskScanner scan(World world, long minInhabitedTime, int radiusBlocks) {
        int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        return scanInternal(world, null, minInhabitedTime, radiusBlocks, threads, null, false, null);
    }

    public static ActivityMaskScanner scan(World world, long minInhabitedTime, int radiusBlocks, int threadCount) {
        return scanInternal(world, null, minInhabitedTime, radiusBlocks, threadCount, null, false, null);
    }

    public static ActivityMaskScanner scan(World world, @Nullable Mask renderMask, long minInhabitedTime, int radiusBlocks, int threadCount) {
        return scanInternal(world, renderMask, minInhabitedTime, radiusBlocks, threadCount, null, false, null);
    }

    public static ActivityMaskScanner scan(
            World world,
            @Nullable Mask renderMask,
            long minInhabitedTime,
            int radiusBlocks,
            int threadCount,
            @Nullable ItemStorage seedCacheStorage,
            @Nullable ProgressListener progressListener
    ) {
        return scanInternal(world, renderMask, minInhabitedTime, radiusBlocks, threadCount, seedCacheStorage, false, progressListener);
    }

    private static ActivityMaskScanner scanInternal(
            World world,
            @Nullable Mask renderMask,
            long minInhabitedTime,
            int radiusBlocks,
            int threadCount,
            @Nullable ItemStorage seedCacheStorage,
            boolean readOnlyCache,
            @Nullable ProgressListener progressListener
    ) {
        if (!(world instanceof MCAWorld mcaWorld)) {
            Logger.global.logWarning("Activity mask is only supported for MCA worlds; skipping.");
            return new ActivityMaskScanner(new RegionBitmap(), new RegionBitmap(), radiusBlocks);
        }
        return scanDirInternal(
                mcaWorld.getDimensionFolder(), renderMask, minInhabitedTime, radiusBlocks,
                threadCount, seedCacheStorage, readOnlyCache, progressListener
        );
    }

    private static ActivityMaskScanner scanDirInternal(
            Path dimDir,
            @Nullable Mask renderMask,
            long minInhabitedTime,
            int radiusBlocks,
            int threadCount,
            @Nullable ItemStorage seedCacheStorage,
            boolean readOnlyCache,
            @Nullable ProgressListener progressListener
    ) {
        long t0 = System.nanoTime();
        long nowMs = System.currentTimeMillis();
        int threads = Math.max(1, threadCount);
        int expandBlocks = Math.max(0, radiusBlocks);

        Map<Long, Path> poiByKey = indexRegionFiles(dimDir.resolve("poi"));
        Map<Long, Path> regByKey = indexRegionFiles(dimDir.resolve("region"));
        int totalDirRegions = regByKey.size();

        TreeSet<Long> candidateKeys = new TreeSet<>((a, b) -> {
            int ax = chunkX(a), bx = chunkX(b);
            if (ax != bx) return Integer.compare(ax, bx);
            return Integer.compare(chunkZ(a), chunkZ(b));
        });
        int scannedRegions = 0;
        for (Long rk : regByKey.keySet()) {
            if (isRegionWithinExpandedMask(chunkX(rk), chunkZ(rk), renderMask, expandBlocks)) {
                candidateKeys.add(rk);
                scannedRegions++;
            }
        }
        for (Long rk : poiByKey.keySet()) {
            if (isRegionWithinExpandedMask(chunkX(rk), chunkZ(rk), renderMask, expandBlocks)) {
                candidateKeys.add(rk);
            }
        }

        long[] targetKeys = new long[candidateKeys.size()];
        int ki = 0;
        for (Long rk : candidateKeys) targetKeys[ki++] = rk;
        int totalTargets = targetKeys.length;

        if (progressListener != null) {
            progressListener.onProgress(0, totalTargets);
        }

        Map<Long, CachedRegionSeeds> prevCache = readSeedCache(seedCacheStorage, minInhabitedTime);
        ConcurrentHashMap<Long, CachedRegionSeeds> nextCache = new ConcurrentHashMap<>(Math.max(16, totalTargets));

        RegionBitmap seeds = new RegionBitmap();
        AtomicLong inhabCount = new AtomicLong();
        AtomicLong poiCount = new AtomicLong();
        AtomicLong beCount = new AtomicLong();
        AtomicInteger cacheHits = new AtomicInteger();
        AtomicInteger cacheMisses = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        AtomicBoolean loggedStart = new AtomicBoolean(false);

        if (totalTargets > 0) {
            int poolSize = Math.min(threads, totalTargets);
            AtomicInteger cursor = new AtomicInteger(0);
            Runnable worker = () -> {
                try (FastNbtScanner scanner = new FastNbtScanner()) {
                    long[] localBits = new long[16];
                    while (!Thread.currentThread().isInterrupted()) {
                        int idx = cursor.getAndIncrement();
                        if (idx >= totalTargets) break;
                        long rk = targetKeys[idx];
                        int rx = chunkX(rk);
                        int rz = chunkZ(rk);
                        Path regFile = regByKey.get(rk);
                        Path poiFile = poiByKey.get(rk);

                        long regMtime = -1L, regSize = -1L;
                        if (regFile != null) {
                            try {
                                BasicFileAttributes attrs = Files.readAttributes(regFile, BasicFileAttributes.class);
                                regMtime = attrs.lastModifiedTime().toMillis();
                                regSize = attrs.size();
                            } catch (IOException ignore) {
                                regFile = null;
                            }
                        }

                        long poiMtime = -1L, poiSize = -1L;
                        if (poiFile != null) {
                            try {
                                BasicFileAttributes attrs = Files.readAttributes(poiFile, BasicFileAttributes.class);
                                poiMtime = attrs.lastModifiedTime().toMillis();
                                poiSize = attrs.size();
                            } catch (IOException ignore) {
                                poiFile = null;
                            }
                        }

                        CachedRegionSeeds hit = prevCache.get(rk);
                        if (hit != null && hit.matches(regMtime, regSize, poiMtime, poiSize, nowMs)) {
                            seeds.orRegion(rx, rz, hit.seedBits);
                            if (hit.inhabHits > 0) inhabCount.addAndGet(hit.inhabHits);
                            if (hit.poiHits > 0) poiCount.addAndGet(hit.poiHits);
                            if (hit.beHits > 0) beCount.addAndGet(hit.beHits);
                            nextCache.put(rk, hit);
                            cacheHits.incrementAndGet();
                        } else {
                            if (totalTargets >= 64 && loggedStart.compareAndSet(false, true)) {
                                Logger.global.logInfo(String.format(
                                        "ActivityMaskScanner: scanning active/modified regions (target=%d, cached_candidates=%d, threads=%d)...",
                                        totalTargets, prevCache.size(), poolSize
                                ));
                            }
                            Arrays.fill(localBits, 0L);
                            int[] counts = new int[3]; // [0]=inhab, [1]=poi, [2]=be
                            boolean ioOk = true;

                            if (poiFile != null) {
                                if (!scanner.scanPoiRegionFile(poiFile, (lx, lz) -> {
                                    RegionBitmap.setLocal(localBits, lx, lz);
                                    counts[1]++;
                                })) {
                                    ioOk = false;
                                }
                            }
                            if (regFile != null) {
                                if (!scanner.scanWorldRegionFile(regFile, (lx, lz, res) -> {
                                    if (!res.valid) return;
                                    boolean hInhab = res.hasInhabited && res.inhabitedTime >= minInhabitedTime;
                                    boolean hBe = res.hasPlayerBe;
                                    if (hInhab) counts[0]++;
                                    if (hBe) counts[2]++;
                                    if (hInhab || hBe) {
                                        RegionBitmap.setLocal(localBits, lx, lz);
                                    }
                                })) {
                                    ioOk = false;
                                }
                            }

                            seeds.orRegion(rx, rz, localBits);
                            if (counts[0] > 0) inhabCount.addAndGet(counts[0]);
                            if (counts[1] > 0) poiCount.addAndGet(counts[1]);
                            if (counts[2] > 0) beCount.addAndGet(counts[2]);
                            cacheMisses.incrementAndGet();

                            if (ioOk) {
                                nextCache.put(rk, new CachedRegionSeeds(
                                        rx, rz, regMtime, regSize, poiMtime, poiSize,
                                        counts[0], counts[1], counts[2], localBits.clone()
                                ));
                            }
                        }

                        int done = completed.incrementAndGet();
                        if (progressListener != null) {
                            progressListener.onProgress(done, totalTargets);
                        }
                    }
                }
            };

            runPoolWorkers(poolSize, worker);
        }

        // Preserve still-existing regions outside the current renderMask so expanding renderMask reuses them
        if (seedCacheStorage != null && !readOnlyCache) {
            for (Map.Entry<Long, CachedRegionSeeds> e : prevCache.entrySet()) {
                Long rk = e.getKey();
                if (!nextCache.containsKey(rk) && (regByKey.containsKey(rk) || poiByKey.containsKey(rk))) {
                    nextCache.put(rk, e.getValue());
                }
            }
            if (cacheMisses.get() > 0 || prevCache.size() != nextCache.size()) {
                writeSeedCache(seedCacheStorage, minInhabitedTime, nextCache.values());
            }
        }

        RegionBitmap active = dilateEuclidean(seeds, radiusBlocks);
        long dtMs = (System.nanoTime() - t0) / 1_000_000L;
        if (cacheHits.get() > 0) {
            Logger.global.logInfo(String.format(
                    "ActivityMaskScanner: %d seed chunks (inhabited=%d, poi=%d, player_be=%d) -> %d active chunks (R=%d), scanned %d new + %d cached / %d regions in %d ms (%d threads)",
                    seeds.count(), inhabCount.get(), poiCount.get(), beCount.get(), active.count(), radiusBlocks,
                    cacheMisses.get(), cacheHits.get(), totalDirRegions, dtMs, threads
            ));
        } else {
            Logger.global.logInfo(String.format(
                    "ActivityMaskScanner: %d seed chunks (inhabited=%d, poi=%d, player_be=%d) -> %d active chunks (R=%d), scanned %d / %d regions in %d ms (%d threads)",
                    seeds.count(), inhabCount.get(), poiCount.get(), beCount.get(), active.count(), radiusBlocks,
                    scannedRegions, totalDirRegions, dtMs, threads
            ));
        }
        return new ActivityMaskScanner(seeds, active, radiusBlocks);
    }

    /**
     * Single-pass multi-threshold scan used by `--estimate` and `--benchmark-sample`.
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
        return scanForEstimate(dimDir, tileGrid, chunkGrid, renderMask, lowresTileSize, lodCount, lodFactor, minInhabitedTime, radiusBlocks, threadCount, null);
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
        return scanForEstimate(dimDir, tileGrid, chunkGrid, renderMask, lowresTileSize, lodCount, lodFactor, minInhabitedTime, radiusBlocks, threadCount, null);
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
            int threadCount,
            @Nullable ProgressListener progressListener
    ) {
        return scanForEstimate(
                dimDir, tileGrid, chunkGrid, renderMask, lowresTileSize, lodCount, lodFactor,
                minInhabitedTime, radiusBlocks, threadCount, List.of(), progressListener
        );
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
            int threadCount,
            List<ActivityMask> customActivityMasks,
            @Nullable ProgressListener progressListener
    ) {
        int threads = Math.max(1, threadCount);
        long t0 = System.nanoTime();

        RegionBitmap populated = new RegionBitmap();
        RegionBitmap poiSeeds = new RegionBitmap();
        RegionBitmap beSeeds = new RegionBitmap();
        RegionBitmap inhabConfig = new RegionBitmap();
        RegionBitmap[] inhabPrev = new RegionBitmap[PREVIEW_THRESHOLDS.length];
        for (int i = 0; i < inhabPrev.length; i++) inhabPrev[i] = new RegionBitmap();

        long[] customThresholds = customActivityMasks.stream()
                .mapToLong(ActivityMask::getMinInhabitedTime)
                .distinct()
                .toArray();
        RegionBitmap[] inhabCustom = new RegionBitmap[customThresholds.length];
        for (int i = 0; i < customThresholds.length; i++) inhabCustom[i] = new RegionBitmap();

        AtomicLong inhabCount = new AtomicLong();
        AtomicLong poiCount = new AtomicLong();
        AtomicLong beCount = new AtomicLong();

        int expandBlocks = Math.max(0, radiusBlocks);
        for (int r : PREVIEW_RADII) {
            if (r > expandBlocks) expandBlocks = r;
        }
        for (ActivityMask am : customActivityMasks) {
            if (am.getRadius() > expandBlocks) expandBlocks = am.getRadius();
        }

        Map<Long, Path> poiByKey = indexRegionFiles(dimDir.resolve("poi"));
        Map<Long, Path> regByKey = indexRegionFiles(dimDir.resolve("region"));
        int totalDirRegions = regByKey.size();
        int strictMaskRegions = 0;

        TreeSet<Long> candidateKeys = new TreeSet<>((a, b) -> {
            int ax = chunkX(a), bx = chunkX(b);
            if (ax != bx) return Integer.compare(ax, bx);
            return Integer.compare(chunkZ(a), chunkZ(b));
        });
        for (Long rk : regByKey.keySet()) {
            int rx = chunkX(rk), rz = chunkZ(rk);
            if (renderMask == null || isRegionWithinExpandedMask(rx, rz, renderMask, 0)) {
                strictMaskRegions++;
            }
            if (isRegionWithinExpandedMask(rx, rz, renderMask, expandBlocks)) {
                candidateKeys.add(rk);
            }
        }
        for (Long rk : poiByKey.keySet()) {
            if (isRegionWithinExpandedMask(chunkX(rk), chunkZ(rk), renderMask, expandBlocks)) {
                candidateKeys.add(rk);
            }
        }

        long[] targetKeys = new long[candidateKeys.size()];
        int ki = 0;
        for (Long rk : candidateKeys) targetKeys[ki++] = rk;
        int totalTargets = targetKeys.length;
        if (progressListener != null) {
            progressListener.onProgress(0, totalTargets);
        }

        if (totalTargets > 0) {
            int poolSize = Math.min(threads, totalTargets);
            AtomicInteger cursor = new AtomicInteger(0);
            AtomicInteger completed = new AtomicInteger(0);
            Runnable worker = () -> {
                try (FastNbtScanner scanner = new FastNbtScanner()) {
                    long[] localPop = new long[16];
                    long[] localPoi = new long[16];
                    long[] localBe = new long[16];
                    long[] localInhabCfg = new long[16];
                    long[][] localInhabPrev = new long[PREVIEW_THRESHOLDS.length][16];
                    long[][] localInhabCustom = new long[customThresholds.length][16];

                    while (!Thread.currentThread().isInterrupted()) {
                        int idx = cursor.getAndIncrement();
                        if (idx >= totalTargets) break;
                        long rk = targetKeys[idx];
                        int rx = chunkX(rk);
                        int rz = chunkZ(rk);

                        Path poiFile = poiByKey.get(rk);
                        if (poiFile != null) {
                            Arrays.fill(localPoi, 0L);
                            int[] pHits = {0};
                            scanner.scanPoiRegionFile(poiFile, (lx, lz) -> {
                                RegionBitmap.setLocal(localPoi, lx, lz);
                                pHits[0]++;
                            });
                            poiSeeds.orRegion(rx, rz, localPoi);
                            if (pHits[0] > 0) poiCount.addAndGet(pHits[0]);
                        }

                        Path regFile = regByKey.get(rk);
                        if (regFile != null) {
                            Arrays.fill(localPop, 0L);
                            Arrays.fill(localBe, 0L);
                            Arrays.fill(localInhabCfg, 0L);
                            for (long[] arr : localInhabPrev) Arrays.fill(arr, 0L);
                            for (long[] arr : localInhabCustom) Arrays.fill(arr, 0L);
                            int[] counts = new int[2]; // [0]=inhab, [1]=be

                            scanner.scanWorldRegionFile(regFile, (lx, lz, res) -> {
                                if (!res.valid) return;
                                RegionBitmap.setLocal(localPop, lx, lz);
                                if (res.hasInhabited) {
                                    long it = res.inhabitedTime;
                                    if (it >= minInhabitedTime) {
                                        RegionBitmap.setLocal(localInhabCfg, lx, lz);
                                        counts[0]++;
                                    }
                                    for (int ti = 0; ti < PREVIEW_THRESHOLDS.length; ti++) {
                                        if (it >= PREVIEW_THRESHOLDS[ti]) {
                                            RegionBitmap.setLocal(localInhabPrev[ti], lx, lz);
                                        }
                                    }
                                    for (int ci = 0; ci < customThresholds.length; ci++) {
                                        if (it >= customThresholds[ci]) {
                                            RegionBitmap.setLocal(localInhabCustom[ci], lx, lz);
                                        }
                                    }
                                }
                                if (res.hasPlayerBe) {
                                    RegionBitmap.setLocal(localBe, lx, lz);
                                    counts[1]++;
                                }
                            });

                            populated.orRegion(rx, rz, localPop);
                            inhabConfig.orRegion(rx, rz, localInhabCfg);
                            beSeeds.orRegion(rx, rz, localBe);
                            for (int ti = 0; ti < PREVIEW_THRESHOLDS.length; ti++) {
                                inhabPrev[ti].orRegion(rx, rz, localInhabPrev[ti]);
                            }
                            for (int ci = 0; ci < customThresholds.length; ci++) {
                                inhabCustom[ci].orRegion(rx, rz, localInhabCustom[ci]);
                            }
                            if (counts[0] > 0) inhabCount.addAndGet(counts[0]);
                            if (counts[1] > 0) beCount.addAndGet(counts[1]);
                        }

                        int done = completed.incrementAndGet();
                        if (progressListener != null) {
                            progressListener.onProgress(done, totalTargets);
                        }
                    }
                }
            };

            runPoolWorkers(poolSize, worker);
        }

        // Bind any custom ActivityMask instances from the map configuration using the exact same scan pass
        if (!customActivityMasks.isEmpty()) {
            Map<Long, RegionBitmap> customSeedsByThreshold = new HashMap<>();
            for (int ci = 0; ci < customThresholds.length; ci++) {
                RegionBitmap cSeeds = new RegionBitmap();
                cSeeds.mergeFrom(inhabCustom[ci]);
                cSeeds.mergeFrom(poiSeeds);
                cSeeds.mergeFrom(beSeeds);
                customSeedsByThreshold.put(customThresholds[ci], cSeeds);
            }
            Map<String, RegionBitmap> dilatedCache = new HashMap<>();
            for (ActivityMask am : customActivityMasks) {
                String key = am.getMinInhabitedTime() + ":" + am.getRadius();
                RegionBitmap dil = dilatedCache.computeIfAbsent(key, _ ->
                        dilateEuclidean(customSeedsByThreshold.get(am.getMinInhabitedTime()), am.getRadius()));
                am.bind(dil);
            }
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
                if (renderMask.test(bMinX, Integer.MIN_VALUE, bMinZ, bMinX + 15, Integer.MAX_VALUE, bMinZ + 15) == Tristate.FALSE) {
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
                    if (renderMask.test(bMinX, Integer.MIN_VALUE, bMinZ, bMinX + 15, Integer.MAX_VALUE, bMinZ + 15) == Tristate.FALSE) {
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
                strictMaskRegions,
                totalDirRegions,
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

    private static Map<Long, Path> indexRegionFiles(Path dir) {
        if (!Files.isDirectory(dir)) return Map.of();
        Map<Long, Path> out = new HashMap<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(p -> {
                Matcher m = REGION_FILE_PATTERN.matcher(p.getFileName().toString());
                if (m.matches()) {
                    int rx = Integer.parseInt(m.group(1));
                    int rz = Integer.parseInt(m.group(2));
                    out.put(chunkKey(rx, rz), p);
                }
            });
        } catch (IOException ex) {
            Logger.global.logWarning("ActivityMaskScanner: failed listing " + dir + ": " + ex.getMessage());
        }
        return out;
    }

    private static void runPoolWorkers(int poolSize, Runnable worker) {
        if (poolSize <= 1) {
            worker.run();
            return;
        }
        ExecutorService pool = Executors.newFixedThreadPool(poolSize, r -> {
            Thread t = new Thread(r, "BlueMap-ActivityScan-Worker");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>(poolSize);
            for (int i = 0; i < poolSize; i++) {
                futures.add(pool.submit(worker));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (ExecutionException ex) {
                    Logger.global.logWarning("ActivityMaskScanner worker error: " + ex.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    static Map<Long, CachedRegionSeeds> readSeedCache(@Nullable ItemStorage storage, long expectedMinInhabitedTime) {
        if (storage == null) return Map.of();
        try {
            if (!storage.exists()) return Map.of();
            try (CompressedInputStream compressed = storage.read()) {
                if (compressed == null) return Map.of();
                try (DataInputStream in = new DataInputStream(compressed.decompress())) {
                    if (in.readByte() != SEED_CACHE_MAGIC_0
                            || in.readByte() != SEED_CACHE_MAGIC_1
                            || in.readByte() != SEED_CACHE_VERSION) {
                        return Map.of();
                    }
                    long cachedThreshold = in.readLong();
                    if (cachedThreshold != expectedMinInhabitedTime) {
                        return Map.of();
                    }
                    int count = in.readInt();
                    if (count < 0 || count > 10_000_000) return Map.of();
                    Map<Long, CachedRegionSeeds> map = HashMap.newHashMap(count);
                    for (int i = 0; i < count; i++) {
                        int rx = in.readInt();
                        int rz = in.readInt();
                        long rMtime = in.readLong();
                        long rSize = in.readLong();
                        long pMtime = in.readLong();
                        long pSize = in.readLong();
                        int inhab = in.readInt();
                        int poi = in.readInt();
                        int be = in.readInt();
                        int wordMask = in.readUnsignedShort();
                        long[] bits = new long[16];
                        for (int w = 0; w < 16; w++) {
                            if ((wordMask & (1 << w)) != 0) {
                                bits[w] = in.readLong();
                            }
                        }
                        map.put(chunkKey(rx, rz), new CachedRegionSeeds(
                                rx, rz, rMtime, rSize, pMtime, pSize, inhab, poi, be, bits
                        ));
                    }
                    return map;
                }
            }
        } catch (Exception ex) {
            Logger.global.logDebug("ActivityMaskScanner: ignoring unreadable seed cache: " + ex);
            return Map.of();
        }
    }

    static void writeSeedCache(ItemStorage storage, long minInhabitedTime, Collection<CachedRegionSeeds> entries) {
        try {
            List<CachedRegionSeeds> sorted = new ArrayList<>(entries);
            sorted.sort(Comparator.comparingInt((CachedRegionSeeds c) -> c.rx).thenComparingInt(c -> c.rz));
            storage.write((OutputStream rawOut) -> {
                DataOutputStream out = new DataOutputStream(rawOut);
                out.writeByte(SEED_CACHE_MAGIC_0);
                out.writeByte(SEED_CACHE_MAGIC_1);
                out.writeByte(SEED_CACHE_VERSION);
                out.writeLong(minInhabitedTime);
                out.writeInt(sorted.size());
                for (CachedRegionSeeds c : sorted) {
                    out.writeInt(c.rx);
                    out.writeInt(c.rz);
                    out.writeLong(c.regMtimeMs);
                    out.writeLong(c.regSize);
                    out.writeLong(c.poiMtimeMs);
                    out.writeLong(c.poiSize);
                    out.writeInt(c.inhabHits);
                    out.writeInt(c.poiHits);
                    out.writeInt(c.beHits);
                    int wordMask = 0;
                    for (int w = 0; w < 16; w++) {
                        if (c.seedBits[w] != 0L) wordMask |= (1 << w);
                    }
                    out.writeShort(wordMask);
                    for (int w = 0; w < 16; w++) {
                        if ((wordMask & (1 << w)) != 0) {
                            out.writeLong(c.seedBits[w]);
                        }
                    }
                }
                out.flush();
            });
        } catch (Exception ex) {
            Logger.global.logWarning("ActivityMaskScanner: failed saving seed cache: " + ex);
        }
    }

    /**
     * Reusable per-worker whole-region sequential reader + zero-allocation streaming binary NBT scanner.
     */
    static final class FastNbtScanner implements AutoCloseable {
        private static final int MAX_WHOLE_FILE_BYTES = 32 * 1024 * 1024;
        private static final byte[] INHABITED_TIME_UTF8 = "InhabitedTime".getBytes(StandardCharsets.UTF_8);
        private static final byte[] BLOCK_ENTITIES_UTF8 = "block_entities".getBytes(StandardCharsets.UTF_8);
        private static final byte[] LOOT_TABLE_UTF8 = "LootTable".getBytes(StandardCharsets.UTF_8);
        private static final byte[] ECTIONS_UTF8 = "ections".getBytes(StandardCharsets.UTF_8);
        private static final byte[] ECORDS_UTF8 = "ecords".getBytes(StandardCharsets.UTF_8);

        static final class ChunkScanResult {
            boolean valid;
            boolean hasInhabited;
            long inhabitedTime;
            boolean hasPlayerBe;
        }

        @FunctionalInterface
        interface WorldChunkVisitor {
            void visit(int lx, int lz, ChunkScanResult result);
        }

        @FunctionalInterface
        interface PoiChunkVisitor {
            void visitHit(int lx, int lz);
        }

        private byte[] fileBuf = new byte[1024 * 1024];
        private final long[] sectorTable = new long[1024];
        private final Inflater inflater = new Inflater(false);
        private final byte[] inflateBuf = new byte[16384];
        private final byte[] nameBuf = new byte[64];
        private final ChunkScanResult result = new ChunkScanResult();

        private byte[] rawBuf = inflateBuf;
        private int pos;
        private int limit;
        private boolean useInflater;
        private @Nullable InputStream fallbackStream;

        boolean scanWorldRegionFile(Path path, WorldChunkVisitor visitor) {
            return scanRegionFileInternal(path, (buf, off, len, compType, lx, lz) -> {
                scanRegionChunkPayload(buf, off, len, compType);
                if (result.valid) {
                    visitor.visit(lx, lz, result);
                }
            });
        }

        boolean scanPoiRegionFile(Path path, PoiChunkVisitor visitor) {
            return scanRegionFileInternal(path, (buf, off, len, compType, lx, lz) -> {
                if (scanPoiChunkPayload(buf, off, len, compType)) {
                    visitor.visitHit(lx, lz);
                }
            });
        }

        @FunctionalInterface
        private interface RawChunkHandler {
            void handle(byte[] buf, int payloadOff, int payloadLen, int compType, int lx, int lz) throws IOException;
        }

        private boolean scanRegionFileInternal(Path path, RawChunkHandler handler) {
            try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
                long fileSize = ch.size();
                if (fileSize < 8192L) return true;

                if (fileSize <= MAX_WHOLE_FILE_BYTES) {
                    int totalBytes = (int) fileSize;
                    if (fileBuf.length < totalBytes) {
                        fileBuf = new byte[Math.min(MAX_WHOLE_FILE_BYTES, Integer.highestOneBit(totalBytes - 1) << 1)];
                        if (fileBuf.length < totalBytes) fileBuf = new byte[totalBytes];
                    }
                    readFullyChannel(ch, 0L, fileBuf, totalBytes);

                    int count = extractSortedSectors(fileBuf, totalBytes);
                    for (int idx = 0; idx < count; idx++) {
                        long entry = sectorTable[idx];
                        int sectorOffset = (int) (entry >>> 20);
                        int chunkIdx = (int) (entry & 0x3FFL);
                        int byteOffset = sectorOffset << 12;
                        if (byteOffset + 5 > totalBytes) continue;
                        int len = readIntBE(fileBuf, byteOffset);
                        int compType = fileBuf[byteOffset + 4] & 0xFF;
                        if (len <= 1 || byteOffset + 4 + len > totalBytes) continue;
                        int lx = chunkIdx & 31;
                        int lz = chunkIdx >>> 5;
                        try {
                            handler.handle(fileBuf, byteOffset + 5, len - 1, compType, lx, lz);
                        } catch (Exception ex) {
                            Logger.global.logDebug("ActivityMaskScanner skipped unreadable chunk: " + ex);
                        }
                    }
                } else {
                    // Fallback for oversized (>32 MiB) modded region files: read 4 KiB header, then sequential sorted chunks
                    readFullyChannel(ch, 0L, fileBuf, 4096);
                    int count = extractSortedSectors(fileBuf, fileSize);
                    for (int idx = 0; idx < count; idx++) {
                        long entry = sectorTable[idx];
                        long byteOffset = (entry >>> 20) << 12;
                        int sectorCount = (int) ((entry >>> 10) & 0x3FFL);
                        int chunkIdx = (int) (entry & 0x3FFL);
                        int maxBytes = sectorCount << 12;
                        if (byteOffset + 5 > fileSize || maxBytes < 5) continue;
                        int toRead = (int) Math.min((long) maxBytes, fileSize - byteOffset);
                        if (fileBuf.length < toRead) fileBuf = new byte[toRead];
                        readFullyChannel(ch, byteOffset, fileBuf, toRead);
                        int len = readIntBE(fileBuf, 0);
                        int compType = fileBuf[4] & 0xFF;
                        if (len <= 1 || 4 + len > toRead) continue;
                        try {
                            handler.handle(fileBuf, 5, len - 1, compType, chunkIdx & 31, chunkIdx >>> 5);
                        } catch (Exception ex) {
                            Logger.global.logDebug("ActivityMaskScanner skipped unreadable chunk: " + ex);
                        }
                    }
                }
                return true;
            } catch (EOFException ignore) {
                return true;
            } catch (IOException ex) {
                Logger.global.logDebug("ActivityMaskScanner: failed reading " + path + ": " + ex.getMessage());
                return false;
            }
        }

        private int extractSortedSectors(byte[] header, long fileSize) {
            int count = 0;
            for (int i = 0; i < 1024; i++) {
                int o = i << 2;
                int sectorOffset = ((header[o] & 0xFF) << 16) | ((header[o + 1] & 0xFF) << 8) | (header[o + 2] & 0xFF);
                int sectorCount = header[o + 3] & 0xFF;
                if (sectorOffset < 2 || sectorCount == 0) continue;
                if (((long) sectorOffset << 12) + 5L > fileSize) continue;
                sectorTable[count++] = (((long) sectorOffset) << 20) | (((long) sectorCount) << 10) | i;
            }
            Arrays.sort(sectorTable, 0, count);
            return count;
        }

        private static void readFullyChannel(FileChannel ch, long filePos, byte[] dst, int len) throws IOException {
            ByteBuffer bb = ByteBuffer.wrap(dst, 0, len);
            long p = filePos;
            while (bb.hasRemaining()) {
                int n = ch.read(bb, p);
                if (n < 0) throw new EOFException();
                p += n;
            }
        }

        private static int readIntBE(byte[] b, int o) {
            return ((b[o] & 0xFF) << 24)
                    | ((b[o + 1] & 0xFF) << 16)
                    | ((b[o + 2] & 0xFF) << 8)
                    | (b[o + 3] & 0xFF);
        }

        ChunkScanResult scanRegionChunkPayload(byte[] src, int off, int len, int compType) throws IOException {
            switch (compType) {
                case 2 -> {
                    resetDeflate(src, off, len);
                    parseRegionRoot();
                }
                case 3 -> {
                    resetRaw(src, off, len);
                    parseRegionRoot();
                }
                case 1 -> {
                    try (InputStream in = Compression.GZIP.decompress(new ByteArrayInputStream(src, off, len))) {
                        resetStream(in);
                        parseRegionRoot();
                    }
                }
                case 4 -> {
                    try (InputStream in = Compression.LZ4.decompress(new ByteArrayInputStream(src, off, len))) {
                        resetStream(in);
                        parseRegionRoot();
                    }
                }
                default -> {
                    result.valid = false;
                    result.hasInhabited = false;
                    result.inhabitedTime = 0L;
                    result.hasPlayerBe = false;
                }
            }
            return result;
        }

        boolean scanPoiChunkPayload(byte[] src, int off, int len, int compType) throws IOException {
            return switch (compType) {
                case 2 -> {
                    resetDeflate(src, off, len);
                    yield parsePoiRoot();
                }
                case 3 -> {
                    resetRaw(src, off, len);
                    yield parsePoiRoot();
                }
                case 1 -> {
                    try (InputStream in = Compression.GZIP.decompress(new ByteArrayInputStream(src, off, len))) {
                        resetStream(in);
                        yield parsePoiRoot();
                    }
                }
                case 4 -> {
                    try (InputStream in = Compression.LZ4.decompress(new ByteArrayInputStream(src, off, len))) {
                        resetStream(in);
                        yield parsePoiRoot();
                    }
                }
                default -> false;
            };
        }

        private void parseRegionRoot() throws IOException {
            result.valid = false;
            result.hasInhabited = false;
            result.inhabitedTime = 0L;
            result.hasPlayerBe = false;

            int rootType = readUnsignedByte();
            if (rootType != 10) return;
            skipBytes(readUnsignedShort());
            result.valid = true;

            boolean seenInhabited = false;
            boolean seenBe = false;
            while (!(seenInhabited && seenBe)) {
                int type = readUnsignedByte();
                if (type == 0) break;
                int nameLen = readUnsignedShort();
                if (nameLen == 13 && type >= 1 && type <= 6) {
                    readFully(nameBuf, 0, 13);
                    if (matches(nameBuf, 0, INHABITED_TIME_UTF8, 13)) {
                        result.inhabitedTime = readNumberAsLong(type);
                        result.hasInhabited = true;
                        seenInhabited = true;
                        continue;
                    }
                    skipPayload(type, 1);
                } else if (nameLen == 14 && type == 9) {
                    readFully(nameBuf, 0, 14);
                    if (matches(nameBuf, 0, BLOCK_ENTITIES_UTF8, 14)) {
                        result.hasPlayerBe = parseBlockEntitiesList(seenInhabited);
                        seenBe = true;
                        continue;
                    }
                    skipPayload(type, 1);
                } else {
                    skipBytes(nameLen);
                    skipPayload(type, 1);
                }
            }
        }

        private boolean parseBlockEntitiesList(boolean canExitChunkImmediately) throws IOException {
            int elemType = readUnsignedByte();
            int count = readInt();
            if (count <= 0 || elemType == 0) return false;
            if (elemType != 10) {
                skipListElements(elemType, count, 2);
                return false;
            }
            boolean found = false;
            for (int i = 0; i < count; i++) {
                if (found) {
                    skipCompoundBody(2);
                    continue;
                }
                boolean hasLootTable = false;
                boolean isPlayerBe = false;
                while (true) {
                    int fType = readUnsignedByte();
                    if (fType == 0) break;
                    int fNameLen = readUnsignedShort();
                    if (fNameLen == 2 && fType == 8) {
                        readFully(nameBuf, 0, 2);
                        if (nameBuf[0] == 'i' && nameBuf[1] == 'd') {
                            int idLen = readUnsignedShort();
                            if (idLen > 0 && idLen <= nameBuf.length) {
                                readFully(nameBuf, 0, idLen);
                                isPlayerBe = isPlayerBeBytes(nameBuf, idLen);
                            } else {
                                skipBytes(idLen);
                            }
                            continue;
                        }
                        skipPayload(fType, 3);
                    } else if (fNameLen == 9) {
                        readFully(nameBuf, 0, 9);
                        if (matches(nameBuf, 0, LOOT_TABLE_UTF8, 9)) {
                            hasLootTable = true;
                        }
                        skipPayload(fType, 3);
                    } else {
                        skipBytes(fNameLen);
                        skipPayload(fType, 3);
                    }
                }
                if (isPlayerBe && !hasLootTable) {
                    if (canExitChunkImmediately) return true;
                    found = true;
                }
            }
            return found;
        }

        private boolean parsePoiRoot() throws IOException {
            int rootType = readUnsignedByte();
            if (rootType != 10) return false;
            skipBytes(readUnsignedShort());

            while (true) {
                int type = readUnsignedByte();
                if (type == 0) return false;
                int nameLen = readUnsignedShort();
                if (nameLen == 8 && type == 10) {
                    readFully(nameBuf, 0, 8);
                    if ((nameBuf[0] == 's' || nameBuf[0] == 'S') && matches(nameBuf, 1, ECTIONS_UTF8, 7)) {
                        while (true) {
                            int secType = readUnsignedByte();
                            if (secType == 0) return false;
                            skipBytes(readUnsignedShort());
                            if (secType != 10) {
                                skipPayload(secType, 2);
                                continue;
                            }
                            if (parsePoiSectionCompound()) return true;
                        }
                    }
                    skipPayload(type, 1);
                } else {
                    skipBytes(nameLen);
                    skipPayload(type, 1);
                }
            }
        }

        private boolean parsePoiSectionCompound() throws IOException {
            while (true) {
                int fType = readUnsignedByte();
                if (fType == 0) return false;
                int fNameLen = readUnsignedShort();
                if (fNameLen == 7 && fType == 9) {
                    readFully(nameBuf, 0, 7);
                    if ((nameBuf[0] == 'r' || nameBuf[0] == 'R') && matches(nameBuf, 1, ECORDS_UTF8, 6)) {
                        int elemType = readUnsignedByte();
                        int count = readInt();
                        if (count <= 0 || elemType == 0) continue;
                        if (elemType != 10) {
                            skipListElements(elemType, count, 3);
                            continue;
                        }
                        for (int i = 0; i < count; i++) {
                            if (parsePoiRecordCompound()) return true;
                        }
                        continue;
                    }
                    skipPayload(fType, 3);
                } else {
                    skipBytes(fNameLen);
                    skipPayload(fType, 3);
                }
            }
        }

        private boolean parsePoiRecordCompound() throws IOException {
            while (true) {
                int rType = readUnsignedByte();
                if (rType == 0) return false;
                int rNameLen = readUnsignedShort();
                if (rNameLen == 4 && rType == 8) {
                    readFully(nameBuf, 0, 4);
                    if (nameBuf[0] == 't' && nameBuf[1] == 'y' && nameBuf[2] == 'p' && nameBuf[3] == 'e') {
                        int valLen = readUnsignedShort();
                        if (valLen > 0 && valLen <= nameBuf.length) {
                            readFully(nameBuf, 0, valLen);
                            if (isPlayerPoiBytes(nameBuf, valLen)) return true;
                        } else {
                            skipBytes(valLen);
                        }
                        continue;
                    }
                    skipPayload(rType, 4);
                } else {
                    skipBytes(rNameLen);
                    skipPayload(rType, 4);
                }
            }
        }

        private static boolean matches(byte[] buf, int bufOff, byte[] target, int len) {
            return Arrays.equals(buf, bufOff, bufOff + len, target, 0, len);
        }

        private static boolean isPlayerBeBytes(byte[] buf, int len) {
            for (byte[] cand : PLAYER_BE_UTF8) {
                if (cand.length == len && Arrays.equals(buf, 0, len, cand, 0, len)) return true;
            }
            return false;
        }

        private static boolean isPlayerPoiBytes(byte[] buf, int len) {
            for (byte[] cand : PLAYER_POI_UTF8) {
                if (cand.length == len && Arrays.equals(buf, 0, len, cand, 0, len)) return true;
            }
            return false;
        }

        private long readNumberAsLong(int tagType) throws IOException {
            return switch (tagType) {
                case 1 -> (byte) readUnsignedByte();
                case 2 -> (short) readUnsignedShort();
                case 3 -> readInt();
                case 4 -> readLong();
                case 5 -> (long) Float.intBitsToFloat(readInt());
                case 6 -> (long) Double.longBitsToDouble(readLong());
                default -> throw new IOException("Non-numeric NBT tag: " + tagType);
            };
        }

        private void skipPayload(int tagType, int depth) throws IOException {
            if (depth > 512) throw new IOException("NBT nesting depth exceeded 512");
            switch (tagType) {
                case 0 -> {}
                case 1 -> skipBytes(1);
                case 2 -> skipBytes(2);
                case 3, 5 -> skipBytes(4);
                case 4, 6 -> skipBytes(8);
                case 7 -> {
                    int len = readInt();
                    if (len < 0) throw new IOException("Negative byte array length: " + len);
                    skipBytes(len);
                }
                case 8 -> skipBytes(readUnsignedShort());
                case 9 -> {
                    int elemType = readUnsignedByte();
                    int count = readInt();
                    if (count > 0 && elemType != 0) {
                        skipListElements(elemType, count, depth + 1);
                    }
                }
                case 10 -> skipCompoundBody(depth + 1);
                case 11 -> {
                    int len = readInt();
                    if (len < 0) throw new IOException("Negative int array length: " + len);
                    skipBytes((long) len << 2);
                }
                case 12 -> {
                    int len = readInt();
                    if (len < 0) throw new IOException("Negative long array length: " + len);
                    skipBytes((long) len << 3);
                }
                default -> throw new IOException("Unknown NBT tag type: " + tagType);
            }
        }

        private void skipListElements(int elemType, int count, int depth) throws IOException {
            switch (elemType) {
                case 1 -> skipBytes(count);
                case 2 -> skipBytes((long) count << 1);
                case 3, 5 -> skipBytes((long) count << 2);
                case 4, 6 -> skipBytes((long) count << 3);
                default -> {
                    for (int i = 0; i < count; i++) {
                        skipPayload(elemType, depth);
                    }
                }
            }
        }

        private void skipCompoundBody(int depth) throws IOException {
            if (depth > 512) throw new IOException("NBT nesting depth exceeded 512");
            while (true) {
                int subType = readUnsignedByte();
                if (subType == 0) break;
                skipBytes(readUnsignedShort());
                skipPayload(subType, depth);
            }
        }

        private void resetRaw(byte[] data, int offset, int length) {
            this.useInflater = false;
            this.fallbackStream = null;
            this.rawBuf = data;
            this.pos = offset;
            this.limit = offset + length;
        }

        private void resetDeflate(byte[] compressed, int offset, int length) {
            this.inflater.reset();
            this.inflater.setInput(compressed, offset, length);
            this.useInflater = true;
            this.fallbackStream = null;
            this.rawBuf = this.inflateBuf;
            this.pos = 0;
            this.limit = 0;
        }

        private void resetStream(InputStream in) {
            this.useInflater = false;
            this.fallbackStream = in;
            this.rawBuf = this.inflateBuf;
            this.pos = 0;
            this.limit = 0;
        }

        private boolean fill() throws IOException {
            if (useInflater) {
                try {
                    while (true) {
                        if (inflater.finished() || inflater.needsDictionary()) return false;
                        int n = inflater.inflate(inflateBuf, 0, inflateBuf.length);
                        if (n > 0) {
                            pos = 0;
                            limit = n;
                            return true;
                        }
                        if (inflater.needsInput()) return false;
                    }
                } catch (DataFormatException ex) {
                    throw new IOException("Invalid zlib stream", ex);
                }
            }
            if (fallbackStream != null) {
                int n = fallbackStream.read(inflateBuf, 0, inflateBuf.length);
                if (n <= 0) return false;
                pos = 0;
                limit = n;
                return true;
            }
            return false;
        }

        private int readUnsignedByte() throws IOException {
            if (pos >= limit && !fill()) throw new EOFException();
            return rawBuf[pos++] & 0xFF;
        }

        private int readUnsignedShort() throws IOException {
            if (limit - pos >= 2) {
                int v = ((rawBuf[pos] & 0xFF) << 8) | (rawBuf[pos + 1] & 0xFF);
                pos += 2;
                return v;
            }
            return (readUnsignedByte() << 8) | readUnsignedByte();
        }

        private int readInt() throws IOException {
            if (limit - pos >= 4) {
                int p = pos;
                byte[] b = rawBuf;
                int v = ((b[p] & 0xFF) << 24)
                        | ((b[p + 1] & 0xFF) << 16)
                        | ((b[p + 2] & 0xFF) << 8)
                        | (b[p + 3] & 0xFF);
                pos = p + 4;
                return v;
            }
            return (readUnsignedByte() << 24)
                    | (readUnsignedByte() << 16)
                    | (readUnsignedByte() << 8)
                    | readUnsignedByte();
        }

        private long readLong() throws IOException {
            if (limit - pos >= 8) {
                int p = pos;
                byte[] b = rawBuf;
                long hi = ((b[p] & 0xFFL) << 24) | ((b[p + 1] & 0xFFL) << 16) | ((b[p + 2] & 0xFFL) << 8) | (b[p + 3] & 0xFFL);
                long lo = ((b[p + 4] & 0xFFL) << 24) | ((b[p + 5] & 0xFFL) << 16) | ((b[p + 6] & 0xFFL) << 8) | (b[p + 7] & 0xFFL);
                pos = p + 8;
                return (hi << 32) | lo;
            }
            long hi = readInt() & 0xFFFFFFFFL;
            long lo = readInt() & 0xFFFFFFFFL;
            return (hi << 32) | lo;
        }

        private void readFully(byte[] dst, int off, int len) throws IOException {
            while (len > 0) {
                if (pos >= limit && !fill()) throw new EOFException();
                int avail = Math.min(len, limit - pos);
                System.arraycopy(rawBuf, pos, dst, off, avail);
                pos += avail;
                off += avail;
                len -= avail;
            }
        }

        private void skipBytes(long n) throws IOException {
            while (n > 0) {
                if (pos >= limit && !fill()) throw new EOFException();
                int avail = (int) Math.min(n, (long) (limit - pos));
                pos += avail;
                n -= avail;
            }
        }

        @Override
        public void close() {
            inflater.end();
        }
    }

}
