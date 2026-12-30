package de.bluecolored.bluemap.core.map;

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.map.hires.RenderSettings;
import de.bluecolored.bluemap.core.map.hires.TopOnlyRenderSettings;
import de.bluecolored.bluemap.core.map.mask.Mask;
import de.bluecolored.bluemap.core.util.Grid;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class LowresFillMaskedTest {

    @Test
    public void testTopOnlyOverridesBoundariesAndDisablesHires() {
        RenderSettings maskedDelegate = new RenderSettings() {
            @Override public int getRemoveCavesBelowY() { return 55; }
            @Override public int getCaveDetectionOceanFloor() { return -5; }
            @Override public boolean isCaveDetectionUsesBlockLight() { return false; }
            @Override public float getAmbientLight() { return 0f; }
            @Override public boolean isRenderEdges() { return true; }
            @Override public int getEdgeLightStrength() { return 15; }
            @Override public boolean isIgnoreMissingLightData() { return false; }
            @Override public boolean isSaveHiresLayer() { return true; }
            @Override public boolean isRenderTopOnly() { return false; }
            @Override public Mask getHiresMask() { return Mask.NONE; }
            @Override public Mask getLowresMask() { return Mask.ALL; }
            @Override public Mask getRenderMask() { return Mask.NONE; }
            @Override public boolean isInsideRenderBoundaries(Vector2i tile, Grid tileGrid, boolean allowPartially) { return false; }
            @Override public boolean isInsideRenderBoundaries(int x, int z) { return false; }
            @Override public boolean isInsideRenderBoundaries(int x, int y, int z) { return false; }
        };

        TopOnlyRenderSettings topOnly = new TopOnlyRenderSettings(maskedDelegate);
        assertTrue(topOnly.isRenderTopOnly());
        assertFalse(topOnly.isSaveHiresLayer());
        assertEquals(Mask.ALL, topOnly.getRenderMask());
        assertTrue(topOnly.isInsideRenderBoundaries(new Vector2i(10, 10), new Grid(32), false));
        assertTrue(topOnly.isInsideRenderBoundaries(1000, 1000));
        assertTrue(topOnly.isInsideRenderBoundaries(1000, 64, 1000));
    }

}
