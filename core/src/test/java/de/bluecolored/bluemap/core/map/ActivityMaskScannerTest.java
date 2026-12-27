package de.bluecolored.bluemap.core.map;

import de.bluecolored.bluemap.core.util.Grid;
import org.junit.jupiter.api.Test;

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

}
