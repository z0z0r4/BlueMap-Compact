package de.bluecolored.bluemap.core.map;

import com.flowpowered.math.vector.Vector3i;
import de.bluecolored.bluemap.core.map.mask.BoxMask;
import de.bluecolored.bluemap.core.map.mask.Mask;
import de.bluecolored.bluemap.core.storage.ItemStorage;
import de.bluecolored.bluemap.core.storage.compression.Compression;
import de.bluecolored.bluemap.core.storage.file.FileItemStorage;
import de.bluecolored.bluemap.core.util.Grid;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ActivityMaskScannerTest {

    @Test
    public void testRegionBitmapSetGetAndCount() {
        ActivityMaskScanner.RegionBitmap bm = new ActivityMaskScanner.RegionBitmap();
        bm.set(0, 0);
        bm.set(-1, -1);
        bm.set(32, -33);
        bm.set(0, 0); // duplicate
        assertTrue(bm.get(0, 0));
        assertTrue(bm.get(-1, -1));
        assertTrue(bm.get(32, -33));
        assertFalse(bm.get(1, 0));
        assertEquals(3L, bm.count());

        ActivityMaskScanner.RegionBitmap dil = ActivityMaskScanner.dilateEuclidean(bm, 128);
        assertTrue(dil.get(8, 0));
        assertFalse(dil.get(8, 8));
        assertTrue(dil.count() > 3L);
    }

    @Test
    public void testHasPlayerPoiHandlesModernAndLegacyCasing() {
        Map<String, Object> modern = Map.of(
                "sections", Map.of("4", Map.of(
                        "records", List.of(Map.of("type", "minecraft:nether_portal"))
                ))
        );
        Map<String, Object> legacy118 = Map.of(
                "Sections", Map.of("4", Map.of(
                        "Records", List.of(Map.of("type", "minecraft:nether_portal"))
                ))
        );
        assertTrue(ActivityMaskScanner.hasPlayerPoi(modern));
        assertTrue(ActivityMaskScanner.hasPlayerPoi(legacy118));
    }

    @Test
    public void testEuclideanDilationAndTileLookup() {
        Set<Long> seeds = Set.of(ActivityMaskScanner.chunkKey(0, 0));
        Set<Long> active = ActivityMaskScanner.dilateEuclidean(seeds, 128);
        ActivityMaskScanner scanner = new ActivityMaskScanner(seeds, active, 128);

        // Origin and cardinal radius boundary (8 chunks * 16 = 128 blocks) are INSIDE
        assertTrue(scanner.isChunkActive(0, 0));
        assertTrue(scanner.isChunkActive(8, 0));
        assertTrue(scanner.isChunkActive(-8, 0));
        assertTrue(scanner.isChunkActive(0, 8));
        assertTrue(scanner.isChunkActive(0, -8));

        // Chebyshev corner (8, 8) -> distance = 128 * sqrt(2) ~= 181 > 128 -> OUTSIDE
        assertFalse(scanner.isChunkActive(8, 8));
        assertFalse(scanner.isChunkActive(-8, -8));
        assertFalse(scanner.isChunkActive(9, 0));

        // Tile lookup (32x32 hires tile = 2x2 chunks)
        Grid tileGrid = new Grid(32, 2);
        Grid chunkGrid = new Grid(16);
        assertTrue(scanner.isTileActive(0, 0, tileGrid, chunkGrid));
        assertFalse(scanner.isTileActive(10, 10, tileGrid, chunkGrid));
    }

    @Test
    public void testRegionMaskPreFilterExpansion() {
        // Box covering [-256..255] in X and Z (touches regions (-1,-1), (-1,0), (0,-1), (0,0))
        Mask box = new BoxMask(
                new Vector3i(-256, Integer.MIN_VALUE, -256),
                new Vector3i(255, Integer.MAX_VALUE, 255)
        );

        assertTrue(ActivityMaskScanner.isRegionWithinExpandedMask(0, 0, null, 0));
        assertTrue(ActivityMaskScanner.isRegionWithinExpandedMask(0, 0, box, 0));
        assertTrue(ActivityMaskScanner.isRegionWithinExpandedMask(-1, -1, box, 0));
        assertTrue(ActivityMaskScanner.isRegionWithinExpandedMask(-1, 0, box, 0));
        assertTrue(ActivityMaskScanner.isRegionWithinExpandedMask(0, -1, box, 0));

        // Region (1, 0) spans [512..1023]: excluded at expand=128 (512-128=384 > 255), included at expand=256 (512-256=256 > 255 still excluded), expand=257 (255 <= 255 included)
        assertFalse(ActivityMaskScanner.isRegionWithinExpandedMask(1, 0, box, 128));
        assertFalse(ActivityMaskScanner.isRegionWithinExpandedMask(1, 0, box, 256));
        assertTrue(ActivityMaskScanner.isRegionWithinExpandedMask(1, 0, box, 257));
        assertFalse(ActivityMaskScanner.isRegionWithinExpandedMask(-2, 0, box, 128));
    }

    @Test
    public void testFastNbtScannerAcrossCompressionTypesAndFieldOrders() throws IOException {
        byte[] rawChunkA = buildSyntheticChunkNbt(12345L, true, false, true);  // block_entities before InhabitedTime, LootTable chest + player shulker
        byte[] rawChunkB = buildSyntheticChunkNbt(500L, true, true, false);   // InhabitedTime before block_entities, ONLY LootTable dungeon chest
        byte[] rawPoiHit = buildSyntheticPoiNbt("Sections", "Records", "minecraft:lodestone");
        byte[] rawPoiMiss = buildSyntheticPoiNbt("sections", "records", "minecraft:home");

        int[] compTypes = {1, 2, 3, 4};
        Compression[] comps = {Compression.GZIP, Compression.DEFLATE, Compression.NONE, Compression.LZ4};

        try (ActivityMaskScanner.FastNbtScanner scanner = new ActivityMaskScanner.FastNbtScanner()) {
            for (int i = 0; i < compTypes.length; i++) {
                byte[] encA = compressBytes(rawChunkA, comps[i]);
                ActivityMaskScanner.FastNbtScanner.ChunkScanResult resA =
                        scanner.scanRegionChunkPayload(encA, 0, encA.length, compTypes[i]);
                assertTrue(resA.valid);
                assertTrue(resA.hasInhabited);
                assertEquals(12345L, resA.inhabitedTime);
                assertTrue(resA.hasPlayerBe);

                byte[] encB = compressBytes(rawChunkB, comps[i]);
                ActivityMaskScanner.FastNbtScanner.ChunkScanResult resB =
                        scanner.scanRegionChunkPayload(encB, 0, encB.length, compTypes[i]);
                assertTrue(resB.valid);
                assertTrue(resB.hasInhabited);
                assertEquals(500L, resB.inhabitedTime);
                assertFalse(resB.hasPlayerBe);

                byte[] encPoiHit = compressBytes(rawPoiHit, comps[i]);
                assertTrue(scanner.scanPoiChunkPayload(encPoiHit, 0, encPoiHit.length, compTypes[i]));

                byte[] encPoiMiss = compressBytes(rawPoiMiss, comps[i]);
                assertFalse(scanner.scanPoiChunkPayload(encPoiMiss, 0, encPoiMiss.length, compTypes[i]));
            }
        }
    }

    @Test
    public void testActivitySeedCacheRoundTripAndThresholdInvalidation(@TempDir Path tempDir) {
        ItemStorage cacheFile = new FileItemStorage(tempDir.resolve("activity-seeds.dat"), Compression.GZIP, true);
        long[] bits = new long[16];
        ActivityMaskScanner.RegionBitmap.setLocal(bits, 3, 7);
        ActivityMaskScanner.RegionBitmap.setLocal(bits, 31, 19);

        ActivityMaskScanner.CachedRegionSeeds entry = new ActivityMaskScanner.CachedRegionSeeds(
                -4, 9, 1700000000000L, 4194304L, -1L, -1L, 12, 1, 3, bits
        );
        ActivityMaskScanner.writeSeedCache(cacheFile, 6000L, List.of(entry));

        Map<Long, ActivityMaskScanner.CachedRegionSeeds> loaded = ActivityMaskScanner.readSeedCache(cacheFile, 6000L);
        assertEquals(1, loaded.size());
        ActivityMaskScanner.CachedRegionSeeds hit = loaded.get(ActivityMaskScanner.chunkKey(-4, 9));
        assertTrue(hit.matches(1700000000000L, 4194304L, -1L, -1L, 1700000010000L));
        assertFalse(hit.matches(1700000000001L, 4194304L, -1L, -1L, 1700000010000L));
        assertEquals(12, hit.inhabHits);
        assertEquals(1, hit.poiHits);
        assertEquals(3, hit.beHits);
        assertEquals(bits[7], hit.seedBits[7]);

        // Changing minInhabitedTime invalidates the cache cleanly
        assertTrue(ActivityMaskScanner.readSeedCache(cacheFile, 1200L).isEmpty());
    }

    private static byte[] compressBytes(byte[] raw, Compression comp) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (OutputStream out = comp.compress(baos)) {
            out.write(raw);
        }
        return baos.toByteArray();
    }

    private static byte[] buildSyntheticChunkNbt(
            long inhabitedTime,
            boolean includeSectionsNoise,
            boolean inhabitedFirst,
            boolean includePlayerShulker
    ) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(10); // Root TAG_Compound
        out.writeUTF("");

        out.writeByte(3); // TAG_Int DataVersion
        out.writeUTF("DataVersion");
        out.writeInt(3953);

        if (includeSectionsNoise) {
            // Heavy section noise: TAG_List of TAG_Compound with BYTE_ARRAY(2048), INT_ARRAY(64), LONG_ARRAY(256)
            out.writeByte(9);
            out.writeUTF("sections");
            out.writeByte(10);
            out.writeInt(2);
            for (int s = 0; s < 2; s++) {
                out.writeByte(1);
                out.writeUTF("Y");
                out.writeByte(s);

                out.writeByte(7); // TAG_Byte_Array BlockLight
                out.writeUTF("BlockLight");
                out.writeInt(2048);
                out.write(new byte[2048]);

                out.writeByte(11); // TAG_Int_Array
                out.writeUTF("testInts");
                out.writeInt(16);
                for (int k = 0; k < 16; k++) out.writeInt(k);

                out.writeByte(12); // TAG_Long_Array
                out.writeUTF("data");
                out.writeInt(64);
                for (int k = 0; k < 64; k++) out.writeLong(k);

                out.writeByte(0); // end section compound
            }
        }

        if (inhabitedFirst) {
            writeInhabitedTag(out, inhabitedTime);
            writeBlockEntitiesTag(out, includePlayerShulker);
        } else {
            writeBlockEntitiesTag(out, includePlayerShulker);
            writeInhabitedTag(out, inhabitedTime);
        }

        // Trailing tag after both targets
        out.writeByte(8);
        out.writeUTF("Status");
        out.writeUTF("minecraft:full");

        out.writeByte(0); // Root TAG_End
        out.flush();
        return baos.toByteArray();
    }

    private static void writeInhabitedTag(DataOutputStream out, long inhabitedTime) throws IOException {
        out.writeByte(4); // TAG_Long
        out.writeUTF("InhabitedTime");
        out.writeLong(inhabitedTime);
    }

    private static void writeBlockEntitiesTag(DataOutputStream out, boolean includePlayerShulker) throws IOException {
        out.writeByte(9); // TAG_List
        out.writeUTF("block_entities");
        out.writeByte(10); // TAG_Compound
        out.writeInt(includePlayerShulker ? 2 : 1);

        // Element 0: generated structure container WITH LootTable (must NOT count as player BE!)
        out.writeByte(8);
        out.writeUTF("id");
        out.writeUTF("minecraft:shulker_box");
        out.writeByte(8);
        out.writeUTF("LootTable");
        out.writeUTF("minecraft:chests/end_city_treasure");
        out.writeByte(0);

        if (includePlayerShulker) {
            // Element 1: player-placed shulker_box WITHOUT LootTable (MUST count!)
            out.writeByte(3);
            out.writeUTF("x");
            out.writeInt(10);
            out.writeByte(8);
            out.writeUTF("id");
            out.writeUTF("minecraft:shulker_box");
            out.writeByte(0);
        }
    }

    private static byte[] buildSyntheticPoiNbt(String sectionsKey, String recordsKey, String poiType) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(10);
        out.writeUTF("");

        out.writeByte(10);
        out.writeUTF(sectionsKey);

        out.writeByte(10);
        out.writeUTF("4");

        out.writeByte(9);
        out.writeUTF(recordsKey);
        out.writeByte(10);
        out.writeInt(1);

        out.writeByte(3);
        out.writeUTF("free_tickets");
        out.writeInt(0);
        out.writeByte(8);
        out.writeUTF("type");
        out.writeUTF(poiType);
        out.writeByte(0); // end record

        out.writeByte(0); // end section "4"
        out.writeByte(0); // end sections
        out.writeByte(0); // end root
        out.flush();
        return baos.toByteArray();
    }

}
