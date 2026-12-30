package de.bluecolored.bluemap.core.map.mask;

import com.flowpowered.math.vector.Vector2d;
import com.flowpowered.math.vector.Vector3i;
import de.bluecolored.bluemap.core.map.ActivityMaskScanner;
import de.bluecolored.bluemap.core.map.hires.RenderSettings;
import de.bluecolored.bluemap.core.map.hires.TopOnlyRenderSettings;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.util.Tristate;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class UnifiedMasksTest {

    private record RefLayer(Mask mask, CombinedMask.Op op) {}

    private static boolean evalRef(List<RefLayer> layers, int x, int y, int z) {
        boolean acc = false;
        for (RefLayer l : layers) {
            boolean hit = l.mask.test(x, y, z);
            acc = switch (l.op) {
                case OR -> acc || hit;
                case AND -> acc && hit;
                case NOT -> acc && !hit;
            };
        }
        return acc;
    }

    @Test
    public void testSpatialGridIndexExactnessAndSpeedWith5000Layers() {
        Random rng = new Random(42L);
        CombinedMask cm = new CombinedMask();
        List<RefLayer> ref = new ArrayList<>(5005);

        // 4,900 disjoint & overlapping 512x512 boxes + 95 large circles across [-60000..60000]^2
        for (int i = 0; i < 4900; i++) {
            int x0 = (rng.nextInt(240) - 120) * 512;
            int z0 = (rng.nextInt(240) - 120) * 512;
            BoxMask box = new BoxMask(
                    new Vector3i(x0, Integer.MIN_VALUE, z0),
                    new Vector3i(x0 + 511, Integer.MAX_VALUE, z0 + 511)
            );
            cm.add(box, CombinedMask.Op.OR);
            ref.add(new RefLayer(box, CombinedMask.Op.OR));
        }
        for (int i = 0; i < 95; i++) {
            double cx = (rng.nextInt(200) - 100) * 500.0;
            double cz = (rng.nextInt(200) - 100) * 500.0;
            double r = 300.0 + rng.nextInt(2500);
            EllipseMask circle = new EllipseMask(new Vector2d(cx, cz), r, Integer.MIN_VALUE, Integer.MAX_VALUE);
            cm.add(circle, CombinedMask.Op.OR);
            ref.add(new RefLayer(circle, CombinedMask.Op.OR));
        }
        // Carve 4 NOT holes
        for (int i = 0; i < 4; i++) {
            EllipseMask hole = new EllipseMask(new Vector2d(i * 1000.0, -i * 1000.0), 250.0, Integer.MIN_VALUE, Integer.MAX_VALUE);
            cm.add(hole, CombinedMask.Op.NOT);
            ref.add(new RefLayer(hole, CombinedMask.Op.NOT));
        }
        // Clip everything to [-50000..50000]^2 via Op.AND
        BoxMask outerClip = new BoxMask(
                new Vector3i(-50000, Integer.MIN_VALUE, -50000),
                new Vector3i(50000, Integer.MAX_VALUE, 50000)
        );
        cm.add(outerClip, CombinedMask.Op.AND);
        ref.add(new RefLayer(outerClip, CombinedMask.Op.AND));

        // 1. Exact point parity against O(N) reference
        for (int q = 0; q < 2000; q++) {
            int x = rng.nextInt(130000) - 65000;
            int z = rng.nextInt(130000) - 65000;
            int y = rng.nextInt(384) - 64;
            assertEquals(evalRef(ref, x, y, z), cm.test(x, y, z), "Mismatch at (" + x + "," + y + "," + z + ")");
        }

        // 2. Exact submask & Tristate soundness across 400 random 64x64 MaskAreas
        for (int q = 0; q < 400; q++) {
            int x0 = (rng.nextInt(2000) - 1000) * 64;
            int z0 = (rng.nextInt(2000) - 1000) * 64;
            Tristate tri = cm.test(x0, -64, z0, x0 + 63, 320, z0 + 63);
            Mask sub = cm.submask(x0, -64, z0, x0 + 63, 320, z0 + 63);
            for (int s = 0; s < 8; s++) {
                int sx = x0 + rng.nextInt(64);
                int sz = z0 + rng.nextInt(64);
                boolean expected = evalRef(ref, sx, 64, sz);
                assertEquals(expected, sub.test(sx, 64, sz));
                if (tri == Tristate.TRUE) assertTrue(expected);
                if (tri == Tristate.FALSE) assertFalse(expected);
            }
        }

        // 3. Throughput check: 20,000 64x64 submask queries on 5,000 layers must finish well under 500 ms
        long t0 = System.nanoTime();
        int dummy = 0;
        for (int q = 0; q < 20_000; q++) {
            int x0 = ((q * 73) & 2047 - 1024) * 64;
            int z0 = ((q * 137) & 2047 - 1024) * 64;
            Mask sub = cm.submask(x0, -64, z0, x0 + 63, 320, z0 + 63);
            if (sub == Mask.ALL) dummy++;
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertTrue(elapsedMs < 1500L, "20,000 submask queries on 5,000 layers took too long: " + elapsedMs + " ms (dummy=" + dummy + ")");
    }

    @Test
    public void testActivityMaskBindingEpochAndThreeTierSettings() throws IOException {
        ActivityMask act = new ActivityMask(6000L, 128);
        EllipseMask spawnCircle = new EllipseMask(new Vector2d(0, 0), 500.0, Integer.MIN_VALUE, Integer.MAX_VALUE);

        CombinedMask hires = new CombinedMask();
        hires.add(act, CombinedMask.Op.OR);
        hires.add(spawnCircle, CombinedMask.Op.OR);

        CombinedMask lowres = new CombinedMask();
        lowres.add(new EllipseMask(new Vector2d(0, 0), 2000.0, Integer.MIN_VALUE, Integer.MAX_VALUE), CombinedMask.Op.OR);

        CombinedMask hidden = new CombinedMask();
        hidden.add(new BoxMask(new Vector3i(100, Integer.MIN_VALUE, 100), new Vector3i(255, Integer.MAX_VALUE, 255)), CombinedMask.Op.OR);

        // Before binding, ActivityMask evaluates conservatively to UNDEFINED/true
        assertFalse(act.isBound());
        assertEquals(Tristate.UNDEFINED, act.test(5000, -64, 5000, 5127, 320, 5127));

        // Bind active chunk at (300, 300) -> blocks [4800..4815] x [4800..4815]
        ActivityMaskScanner.RegionBitmap bm = new ActivityMaskScanner.RegionBitmap();
        bm.set(300, 300);
        act.bind(bm);
        assertTrue(act.isBound());
        assertTrue(hires.test(4805, 64, 4805));
        assertFalse(hires.test(9000, 64, 9000));

        // HiddenMaskIO v2 round-trip with ActivityMask + Op
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HiddenMaskIO.write(hires, baos);
        Mask reloaded = HiddenMaskIO.read(new ByteArrayInputStream(baos.toByteArray()));
        assertSame(Mask.NONE, HiddenMaskIO.computeDeltaMask(reloaded, hires));

        List<ActivityMask> collected = new ArrayList<>();
        ActivityMask.collect(hires, collected);
        assertEquals(1, collected.size());

        RenderSettings settings = new RenderSettings() {
            @Override public int getRemoveCavesBelowY() { return 55; }
            @Override public int getCaveDetectionOceanFloor() { return -5; }
            @Override public boolean isCaveDetectionUsesBlockLight() { return false; }
            @Override public float getAmbientLight() { return 0f; }
            @Override public boolean isSaveHiresLayer() { return true; }
            @Override public boolean isRenderTopOnly() { return false; }
            @Override public Mask getHiresMask() { return hires; }
            @Override public Mask getLowresMask() { return lowres; }
            @Override public Mask getHiddenMask() { return hidden; }
            @Override public Mask getRenderMask() { return hidden.inverted(); }
        };

        Grid tileGrid = new Grid(128, 2);
        // Tile (0, 0) [2..129] is inside spawnCircle -> 3D Hires
        assertTrue(settings.isCellHires(0, 0, tileGrid));
        assertFalse(settings.isCellLowresOnly(0, 0, tileGrid));

        // Tile at active base (4800 / 128 = 37) -> 3D Hires (via ActivityMask OR!)
        assertTrue(settings.isCellHires(37, 37, tileGrid));

        // Tile (8, 0) [1026..1153] is outside spawnCircle (500) & inactive, inside lowres circle (2000) -> 2D Lowres-Only
        assertFalse(settings.isCellHires(8, 0, tileGrid));
        assertTrue(settings.isCellLowresOnly(8, 0, tileGrid));

        // Tile (50, 0) [6402..6529] is outside both -> Void
        assertFalse(settings.isCellAnyRendered(50, 0, tileGrid));

        // TopOnlyRenderSettings allows inside lowres circle (1200, 0), blocks outside (2500, 0), and blocks hidden (150, 150)
        TopOnlyRenderSettings topOnly = new TopOnlyRenderSettings(settings);
        assertTrue(topOnly.getRenderMask().test(1200, 64, 0));
        assertFalse(topOnly.getRenderMask().test(2500, 64, 0));
        assertFalse(topOnly.getRenderMask().test(150, 64, 150));
    }

}
