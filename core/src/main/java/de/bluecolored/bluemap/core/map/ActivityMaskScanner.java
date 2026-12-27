package de.bluecolored.bluemap.core.map;

import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.storage.compression.Compression;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.world.World;
import de.bluecolored.bluemap.core.world.mca.MCAWorld;
import de.bluecolored.bluenbt.BlueNBT;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Precomputes an O(1) Euclidean-dilated chunk activity mask directly from the world save:
 *   1. Chunk InhabitedTime >= minInhabitedTime
 *   2. poi/*.mca records with type minecraft:nether_portal or minecraft:lodestone
 *   3. Chunk block_entities without LootTable matching high-precision player-built types
 */
public class ActivityMaskScanner {

    private static final Pattern REGION_FILE_PATTERN = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.mca$");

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

    private final Set<Long> seedChunks;
    private final Set<Long> activeChunks;
    private final int radiusBlocks;

    public ActivityMaskScanner(Set<Long> seedChunks, Set<Long> activeChunks, int radiusBlocks) {
        this.seedChunks = seedChunks;
        this.activeChunks = activeChunks;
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
        return seedChunks.contains(chunkKey(cx, cz));
    }

    public boolean isChunkActive(int cx, int cz) {
        return activeChunks.contains(chunkKey(cx, cz));
    }

    public boolean isTileActive(int tileX, int tileZ, Grid tileGrid, Grid chunkGrid) {
        int minX = tileGrid.getCellMinX(tileX, chunkGrid);
        int maxX = tileGrid.getCellMaxX(tileX, chunkGrid);
        int minZ = tileGrid.getCellMinY(tileZ, chunkGrid);
        int maxZ = tileGrid.getCellMaxY(tileZ, chunkGrid);
        for (int cx = minX; cx <= maxX; cx++) {
            for (int cz = minZ; cz <= maxZ; cz++) {
                if (activeChunks.contains(chunkKey(cx, cz))) return true;
            }
        }
        return false;
    }

    public int getSeedChunkCount() {
        return seedChunks.size();
    }

    public int getActiveChunkCount() {
        return activeChunks.size();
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

    public static ActivityMaskScanner scan(World world, long minInhabitedTime, int radiusBlocks) {
        if (!(world instanceof MCAWorld mcaWorld)) {
            Logger.global.logWarning("Activity mask is only supported for MCA worlds; skipping.");
            return new ActivityMaskScanner(Set.of(), Set.of(), radiusBlocks);
        }

        long t0 = System.nanoTime();
        Path dimDir = mcaWorld.getDimensionFolder();
        BlueNBT blueNBT = new BlueNBT();

        Set<Long> seeds = new HashSet<>();
        int[] counts = new int[3]; // [inhabited, poi, block_entities]

        // 1. Scan poi/*.mca (fast)
        Path poiDir = dimDir.resolve("poi");
        if (Files.isDirectory(poiDir)) {
            scanRegionDir(poiDir, (rx, rz, lx, lz, nbtData) -> {
                try (InputStream in = nbtData) {
                    Object parsed = blueNBT.read(in, Object.class);
                    if (hasPlayerPoi(parsed)) {
                        seeds.add(chunkKey(rx * 32 + lx, rz * 32 + lz));
                        counts[1]++;
                    }
                } catch (Exception ex) {
                    Logger.global.logDebug("ActivityMaskScanner skipped unreadable chunk/entry: " + ex);
                }
            });
        }

        // 2. Scan region/*.mca for InhabitedTime & non-LootTable player block_entities
        Path regionDir = dimDir.resolve("region");
        if (Files.isDirectory(regionDir)) {
            scanRegionDir(regionDir, (rx, rz, lx, lz, nbtData) -> {
                try (InputStream in = nbtData) {
                    Object parsed = blueNBT.read(in, Object.class);
                    if (!(parsed instanceof Map<?, ?> map)) return;
                    boolean hitInhab = false;
                    boolean hitBe = false;

                    Object itObj = map.get("InhabitedTime");
                    if (itObj instanceof Number n && n.longValue() >= minInhabitedTime) {
                        hitInhab = true;
                        counts[0]++;
                    }
                    Object beObj = map.get("block_entities");
                    if (beObj instanceof List<?> beList && hasPlayerBlockEntity(beList)) {
                        hitBe = true;
                        counts[2]++;
                    }
                    if (hitInhab || hitBe) {
                        seeds.add(chunkKey(rx * 32 + lx, rz * 32 + lz));
                    }
                } catch (Exception ex) {
                    Logger.global.logDebug("ActivityMaskScanner skipped unreadable chunk/entry: " + ex);
                }
            });
        }

        Set<Long> active = dilateEuclidean(seeds, radiusBlocks);
        long dtMs = (System.nanoTime() - t0) / 1_000_000L;
        Logger.global.logInfo(String.format(
                "ActivityMaskScanner: %d seed chunks (inhabited=%d, poi=%d, player_be=%d) -> %d active chunks (R=%d) in %d ms",
                seeds.size(), counts[0], counts[1], counts[2], active.size(), radiusBlocks, dtMs
        ));
        return new ActivityMaskScanner(seeds, active, radiusBlocks);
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

    private static boolean hasPlayerBlockEntity(List<?> beList) {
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
        void accept(int rx, int rz, int lx, int lz, InputStream nbtStream) throws IOException;
    }

    private static void scanRegionDir(Path dir, ChunkConsumer consumer) {
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(path -> {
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
                            consumer.accept(rx, rz, lx, lz, decompressed);
                        }
                    }
                } catch (EOFException ignore) {
                } catch (IOException ex) {
                    Logger.global.logDebug("ActivityMaskScanner: failed reading " + path + ": " + ex.getMessage());
                }
            });
        } catch (IOException ex) {
            Logger.global.logWarning("ActivityMaskScanner: failed listing " + dir + ": " + ex.getMessage());
        }
    }

}
