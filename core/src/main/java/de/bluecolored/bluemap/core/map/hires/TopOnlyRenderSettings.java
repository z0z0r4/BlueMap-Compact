package de.bluecolored.bluemap.core.map.hires;

import de.bluecolored.bluemap.core.map.mask.Mask;
import org.jetbrains.annotations.Nullable;

/**
 * Wrapper around {@link RenderSettings} for 2D top-only lowres rendering ({@code lowres-mask AND !hidden-mask}).
 */
public final class TopOnlyRenderSettings implements RenderSettings {
    private final RenderSettings delegate;
    private volatile @Nullable Mask cachedEffectiveMask;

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
    @Override public Mask getHiresMask() { return Mask.NONE; }
    @Override public Mask getLowresMask() { return delegate.getLowresMask(); }
    @Override public Mask getHiddenMask() { return delegate.getHiddenMask(); }

    @Override
    public Mask getRenderMask() {
        Mask cached = this.cachedEffectiveMask;
        if (cached == null) {
            cached = Mask.andNot(delegate.getLowresMask(), delegate.getHiddenMask());
            this.cachedEffectiveMask = cached;
        }
        return cached;
    }
}
