package de.bluecolored.bluemap.core.map.mask;

import de.bluecolored.bluemap.core.map.ActivityMaskScanner;
import de.bluecolored.bluemap.core.util.Tristate;
import lombok.Getter;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * First-class mask primitive matching chunks within Euclidean {@code radius} blocks of player activity seeds
 * ({@code InhabitedTime >= minInhabitedTime}, player POIs, or non-loot player block entities).
 *
 * Before world binding, evaluates conservatively as {@code UNDEFINED}/{@code true} so enclosing {@code AND}
 * masks and {@code hidden-mask} can pre-filter {@code .mca} region scanning.
 */
public final class ActivityMask implements Mask {

    private static final AtomicInteger BIND_EPOCH = new AtomicInteger(1);

    @Getter private final long minInhabitedTime;
    @Getter private final int radius;

    private volatile boolean bound;
    private volatile @Nullable ActivityMaskScanner.RegionBitmap activeChunks;
    private volatile int bMinX = Integer.MIN_VALUE;
    private volatile int bMinZ = Integer.MIN_VALUE;
    private volatile int bMaxX = Integer.MAX_VALUE;
    private volatile int bMaxZ = Integer.MAX_VALUE;

    public ActivityMask(long minInhabitedTime, int radius) {
        this.minInhabitedTime = Math.max(0L, minInhabitedTime);
        this.radius = Math.max(0, radius);
    }

    public static int currentBindEpoch() {
        return BIND_EPOCH.get();
    }

    public boolean isBound() {
        return bound;
    }

    public void bind(ActivityMaskScanner.RegionBitmap activeBitmap) {
        if (activeBitmap == null || activeBitmap.isEmpty()) {
            this.activeChunks = new ActivityMaskScanner.RegionBitmap();
            this.bMinX = 1;
            this.bMinZ = 1;
            this.bMaxX = 0;
            this.bMaxZ = 0;
        } else {
            this.activeChunks = activeBitmap;
            int[] minMax = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
            activeBitmap.forEachChunk((cx, cz) -> {
                if (cx < minMax[0]) minMax[0] = cx;
                if (cz < minMax[1]) minMax[1] = cz;
                if (cx > minMax[2]) minMax[2] = cx;
                if (cz > minMax[3]) minMax[3] = cz;
            });
            if (minMax[0] > minMax[2]) {
                this.bMinX = 1;
                this.bMinZ = 1;
                this.bMaxX = 0;
                this.bMaxZ = 0;
            } else {
                this.bMinX = (int) Math.max((long) Integer.MIN_VALUE, (long) minMax[0] * 16L);
                this.bMinZ = (int) Math.max((long) Integer.MIN_VALUE, (long) minMax[1] * 16L);
                this.bMaxX = (int) Math.min((long) Integer.MAX_VALUE, (long) minMax[2] * 16L + 15L);
                this.bMaxZ = (int) Math.min((long) Integer.MAX_VALUE, (long) minMax[3] * 16L + 15L);
            }
        }
        this.bound = true;
        BIND_EPOCH.incrementAndGet();
    }

    @Override
    public boolean test(int x, int y, int z) {
        if (!bound) return true;
        if (x < bMinX || x > bMaxX || z < bMinZ || z > bMaxZ) return false;
        ActivityMaskScanner.RegionBitmap bm = this.activeChunks;
        return bm != null && bm.get(x >> 4, z >> 4);
    }

    @Override
    public Tristate test(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (!bound) return Tristate.UNDEFINED;
        if (bMinX > bMaxX || maxX < bMinX || minX > bMaxX || maxZ < bMinZ || minZ > bMaxZ) {
            return Tristate.FALSE;
        }
        ActivityMaskScanner.RegionBitmap bm = this.activeChunks;
        if (bm == null) return Tristate.FALSE;

        int cMinX = minX >> 4;
        int cMaxX = maxX >> 4;
        int cMinZ = minZ >> 4;
        int cMaxZ = maxZ >> 4;

        if (cMinX == cMaxX && cMinZ == cMaxZ) {
            return bm.get(cMinX, cMinZ) ? Tristate.TRUE : Tristate.FALSE;
        }

        boolean anyTrue = false;
        boolean anyFalse = false;
        for (int cx = cMinX; cx <= cMaxX; cx++) {
            for (int cz = cMinZ; cz <= cMaxZ; cz++) {
                if (bm.get(cx, cz)) {
                    anyTrue = true;
                } else {
                    anyFalse = true;
                }
                if (anyTrue && anyFalse) return Tristate.UNDEFINED;
            }
        }
        return anyTrue ? Tristate.TRUE : Tristate.FALSE;
    }

    @Override
    public boolean isEdge(int minX, int minZ, int maxX, int maxZ) {
        return test(minX, 0, minZ, maxX, 0, maxZ) == Tristate.UNDEFINED;
    }

    @Override public int boundMinX() { return bound ? bMinX : Integer.MIN_VALUE; }
    @Override public int boundMinZ() { return bound ? bMinZ : Integer.MIN_VALUE; }
    @Override public int boundMaxX() { return bound ? bMaxX : Integer.MAX_VALUE; }
    @Override public int boundMaxZ() { return bound ? bMaxZ : Integer.MAX_VALUE; }

    public static void collect(@Nullable Mask mask, List<ActivityMask> out) {
        if (mask == null || mask == Mask.NONE || mask == Mask.ALL) return;
        if (mask instanceof ActivityMask am) {
            out.add(am);
        } else if (mask instanceof CombinedMask cm) {
            for (CombinedMask.MaskLayer layer : cm.getLayers()) {
                collect(layer.mask(), out);
            }
        } else if (mask instanceof BlurMask bm) {
            collect(bm.getMasks(), out);
        } else if (mask instanceof Mask.AndNotMask an) {
            collect(an.base(), out);
            collect(an.hidden(), out);
        }
    }

}
