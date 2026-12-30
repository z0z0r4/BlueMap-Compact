package de.bluecolored.bluemap.core.map.mask;

import com.flowpowered.math.vector.Vector2d;
import com.flowpowered.math.vector.Vector2i;
import com.flowpowered.math.vector.Vector3i;
import de.bluecolored.bluemap.api.math.Shape;
import de.bluecolored.bluemap.core.map.hires.RenderSettings;
import de.bluecolored.bluemap.core.map.hires.TopOnlyRenderSettings;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.util.Tristate;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class HiddenMasksTest {

    @Test
    public void testCombinedBoxAndCircleHiddenMaskAndNot() {
        BoxMask renderBounds = new BoxMask(
                new Vector3i(-1000, Integer.MIN_VALUE, -1000),
                new Vector3i(1000, Integer.MAX_VALUE, 1000)
        );

        CombinedMask hidden = new CombinedMask();
        // Box 1: [100..255] x [100..255]
        hidden.add(new BoxMask(
                new Vector3i(100, Integer.MIN_VALUE, 100),
                new Vector3i(255, Integer.MAX_VALUE, 255)
        ), true);
        // Circle 2: center (-300, 400), R=60
        hidden.add(new EllipseMask(
                new Vector2d(-300, 400),
                60.0,
                Integer.MIN_VALUE,
                Integer.MAX_VALUE
        ), true);

        Mask effective = Mask.andNot(renderBounds, hidden);

        // Inside box -> hidden (false)
        assertFalse(effective.test(150, 64, 150));
        assertEquals(Tristate.FALSE, effective.test(128, -64, 128, 255, 320, 255));
        assertSame(Mask.NONE, effective.submask(128, -64, 128, 143, 320, 143));

        // Inside circle -> hidden (false)
        assertFalse(effective.test(-300, 70, 400));
        assertFalse(effective.test(-260, 70, 400));

        // Straddling circle boundary -> UNDEFINED
        assertEquals(Tristate.UNDEFINED, effective.test(-300, -64, 400, -200, 320, 500));

        // Normal in-bounds chunk away from hidden areas -> TRUE & submask optimizes to Mask.ALL
        assertTrue(effective.test(0, 64, 0));
        assertEquals(Tristate.TRUE, effective.test(0, -64, 0, 15, 320, 15));
        assertSame(Mask.ALL, effective.submask(0, -64, 0, 15, 320, 15));

        // Outside render-mask -> FALSE
        assertFalse(effective.test(2000, 64, 0));
        assertEquals(Tristate.FALSE, effective.test(1500, -64, 0, 1600, 320, 100));
    }

    @Test
    public void testTopOnlyRenderSettingsCarvesOutHiddenMaskEvenOutsideRenderMask() {
        BoxMask smallRenderMask = new BoxMask(
                new Vector3i(-128, Integer.MIN_VALUE, -128),
                new Vector3i(127, Integer.MAX_VALUE, 127)
        );
        CombinedMask hidden = new CombinedMask();
        // Hidden circle located OUTSIDE render-mask (in the lowres-fill-masked wilderness!)
        hidden.add(new EllipseMask(new Vector2d(500, 500), 80.0, Integer.MIN_VALUE, Integer.MAX_VALUE), true);
        // Hidden box covering an entire 128x128 tile (2, 0) -> [256..383] x [0..127]
        hidden.add(new BoxMask(
                new Vector3i(256, Integer.MIN_VALUE, 0),
                new Vector3i(383, Integer.MAX_VALUE, 127)
        ), true);

        RenderSettings base = new RenderSettings() {
            @Override public int getRemoveCavesBelowY() { return 55; }
            @Override public int getCaveDetectionOceanFloor() { return -5; }
            @Override public boolean isCaveDetectionUsesBlockLight() { return false; }
            @Override public float getAmbientLight() { return 0f; }
            @Override public boolean isSaveHiresLayer() { return true; }
            @Override public boolean isRenderTopOnly() { return false; }
            @Override public Mask getHiresMask() { return smallRenderMask; }
            @Override public Mask getLowresMask() { return Mask.ALL; }
            @Override public Mask getHiddenMask() { return hidden; }
            @Override public Mask getRenderMask() { return hidden.inverted(); }
        };

        Grid tileGrid = new Grid(128, 2);
        // Tile (2, 0) spans [258..385] due to Grid(128, 2) offset=2! Check an interior box [256..400]
        CombinedMask fullTileHidden = new CombinedMask();
        fullTileHidden.add(new BoxMask(
                new Vector3i(tileGrid.getCellMinX(2), Integer.MIN_VALUE, tileGrid.getCellMinY(0)),
                new Vector3i(tileGrid.getCellMaxX(2), Integer.MAX_VALUE, tileGrid.getCellMaxY(0))
        ), true);

        TopOnlyRenderSettings topOnly = new TopOnlyRenderSettings(base);
        assertTrue(topOnly.isRenderTopOnly());
        assertFalse(topOnly.isSaveHiresLayer());

        // Wilderness outside render-mask (e.g. x=800, z=800) IS allowed in TopOnlyRenderSettings
        assertTrue(topOnly.isInsideRenderBoundaries(800, 64, 800));
        assertTrue(topOnly.isInsideRenderBoundaries(800, 800));

        // Secret base inside hidden circle (x=500, z=500) is BLOCKED even in TopOnlyRenderSettings!
        assertFalse(topOnly.isInsideRenderBoundaries(500, 64, 500));
        assertFalse(topOnly.isInsideRenderBoundaries(500, 500));
        assertFalse(topOnly.getRenderMask().test(500, 64, 500));

        // Completely hidden tile check
        RenderSettings fullTileSettings = new RenderSettings() {
            @Override public int getRemoveCavesBelowY() { return 55; }
            @Override public int getCaveDetectionOceanFloor() { return -5; }
            @Override public boolean isCaveDetectionUsesBlockLight() { return false; }
            @Override public float getAmbientLight() { return 0f; }
            @Override public boolean isSaveHiresLayer() { return true; }
            @Override public boolean isRenderTopOnly() { return false; }
            @Override public Mask getHiddenMask() { return fullTileHidden; }
            @Override public Mask getRenderMask() { return fullTileHidden.inverted(); }
        };
        assertTrue(fullTileSettings.isTileCompletelyHidden(new Vector2i(2, 0), tileGrid));
        assertFalse(fullTileSettings.isTileCompletelyHidden(new Vector2i(3, 0), tileGrid));
    }

    @Test
    public void testHiddenMaskIORoundTripAndSymmetricDelta() throws IOException {
        BoxMask boxA = new BoxMask(new Vector3i(0, -64, 0), new Vector3i(100, 320, 100));
        EllipseMask circleB = new EllipseMask(new Vector2d(-500, 250), 75.0, -64, 320);
        PolygonMask polyC = new PolygonMask(Shape.createRect(1000, 1000, 1200, 1200), Integer.MIN_VALUE, Integer.MAX_VALUE);

        CombinedMask m1 = new CombinedMask();
        m1.add(boxA, true);
        m1.add(circleB, true);
        m1.add(polyC, true);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HiddenMaskIO.write(m1, baos);
        Mask loaded = HiddenMaskIO.read(new ByteArrayInputStream(baos.toByteArray()));

        // Unchanged -> Mask.NONE
        assertSame(Mask.NONE, HiddenMaskIO.computeDeltaMask(loaded, m1));

        // Reordered pure-union list -> still Mask.NONE (zero redundant re-renders!)
        CombinedMask reordered = new CombinedMask();
        reordered.add(polyC, true);
        reordered.add(boxA, true);
        reordered.add(circleB, true);
        assertSame(Mask.NONE, HiddenMaskIO.computeDeltaMask(loaded, reordered));

        // Remove circleB -> delta covers ONLY circleB, NOT boxA or polyC!
        CombinedMask withoutCircle = new CombinedMask();
        withoutCircle.add(boxA, true);
        withoutCircle.add(polyC, true);
        Mask deltaRemove = HiddenMaskIO.computeDeltaMask(loaded, withoutCircle);
        assertNotSame(Mask.NONE, deltaRemove);
        assertTrue(deltaRemove.test(-500, 64, 250));
        assertFalse(deltaRemove.test(50, 64, 50));
        assertFalse(deltaRemove.test(1100, 64, 1100));

        // Add a new boxD -> delta covers ONLY boxD!
        BoxMask boxD = new BoxMask(new Vector3i(-900, -64, -900), new Vector3i(-800, 320, -800));
        CombinedMask withBoxD = new CombinedMask();
        withBoxD.add(boxA, true);
        withBoxD.add(polyC, true);
        withBoxD.add(boxD, true);
        Mask deltaAdd = HiddenMaskIO.computeDeltaMask(withoutCircle, withBoxD);
        assertTrue(deltaAdd.test(-850, 64, -850));
        assertFalse(deltaAdd.test(50, 64, 50));
    }

}
