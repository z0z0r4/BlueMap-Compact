package de.bluecolored.bluemap.core.map.hires;

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.map.mask.Mask;
import de.bluecolored.bluemap.core.util.Grid;

/**
 * Wrapper around {@link RenderSettings} binding {@link #isCompactClientPipeline()} to the
 * configured {@link HiresFormat#usesCompactClientPipeline()} value.
 */
public final class HiresRenderSettings implements RenderSettings {
    private final RenderSettings delegate;
    private final boolean compactClientPipeline;

    public HiresRenderSettings(RenderSettings delegate, boolean compactClientPipeline) {
        this.delegate = delegate;
        this.compactClientPipeline = compactClientPipeline;
    }

    @Override public int getRemoveCavesBelowY() { return delegate.getRemoveCavesBelowY(); }
    @Override public int getCaveDetectionOceanFloor() { return delegate.getCaveDetectionOceanFloor(); }
    @Override public boolean isCaveDetectionUsesBlockLight() { return delegate.isCaveDetectionUsesBlockLight(); }
    @Override public float getAmbientLight() { return delegate.getAmbientLight(); }
    @Override public boolean isRenderEdges() { return delegate.isRenderEdges(); }
    @Override public int getEdgeLightStrength() { return delegate.getEdgeLightStrength(); }
    @Override public boolean isIgnoreMissingLightData() { return delegate.isIgnoreMissingLightData(); }
    @Override public boolean isCompactClientPipeline() { return compactClientPipeline; }
    @Override public boolean isSaveHiresLayer() { return delegate.isSaveHiresLayer(); }
    @Override public boolean isRenderTopOnly() { return delegate.isRenderTopOnly(); }
    @Override public Mask getRenderMask() { return delegate.getRenderMask(); }
    @Override public Mask getHiresMask() { return delegate.getHiresMask(); }
    @Override public Mask getLowresMask() { return delegate.getLowresMask(); }
    @Override public Mask getHiddenMask() { return delegate.getHiddenMask(); }
    @Override public boolean isInsideRenderBoundaries(Vector2i cell, Grid grid, boolean allowPartially) {
        return delegate.isInsideRenderBoundaries(cell, grid, allowPartially);
    }
    @Override public boolean isInsideRenderBoundaries(int x, int z) { return delegate.isInsideRenderBoundaries(x, z); }
    @Override public boolean isInsideRenderBoundaries(int x, int y, int z) { return delegate.isInsideRenderBoundaries(x, y, z); }
}
