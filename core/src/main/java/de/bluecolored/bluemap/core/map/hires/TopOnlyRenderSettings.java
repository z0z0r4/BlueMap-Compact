package de.bluecolored.bluemap.core.map.hires;

import de.bluecolored.bluemap.core.map.mask.Mask;
import de.bluecolored.bluemap.core.util.Grid;
import com.flowpowered.math.vector.Vector2i;

/**
 * Wrapper around RenderSettings that forces renderTopOnly=true, saveHiresLayer=false,
 * and allows rendering outside render-mask boundaries so lowres-fill-masked can fill
 * tiles excluded by ANY mask (render-mask, min-inhabited-time, or activity-mask).
 */
public final class TopOnlyRenderSettings implements RenderSettings {
    private final RenderSettings delegate;

    public TopOnlyRenderSettings(RenderSettings delegate) {
        this.delegate = delegate;
    }

    @Override public int getRemoveCavesBelowY() { return delegate.getRemoveCavesBelowY(); }
    @Override public int getCaveDetectionOceanFloor() { return delegate.getCaveDetectionOceanFloor(); }
    @Override public boolean isCaveDetectionUsesBlockLight() { return delegate.isCaveDetectionUsesBlockLight(); }
    @Override public float getAmbientLight() { return delegate.getAmbientLight(); }
    @Override public boolean isRenderEdges() { return delegate.isRenderEdges(); }
    @Override public int getEdgeLightStrength() { return delegate.getEdgeLightStrength(); }
    @Override public boolean isIgnoreMissingLightData() { return delegate.isIgnoreMissingLightData(); }
    @Override public boolean isCompactClientPipeline() { return delegate.isCompactClientPipeline(); }
    @Override public boolean isSaveHiresLayer() { return false; }
    @Override public boolean isRenderTopOnly() { return true; }
    @Override public Mask getRenderMask() { return Mask.ALL; }
    @Override public boolean isInsideRenderBoundaries(Vector2i tile, Grid tileGrid, boolean allowPartially) { return true; }
    @Override public boolean isInsideRenderBoundaries(int x, int z) { return true; }
    @Override public boolean isInsideRenderBoundaries(int x, int y, int z) { return true; }
}
