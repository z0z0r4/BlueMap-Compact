/*
 * This file is part of BlueMap, licensed under the MIT License (MIT).
 *
 * Copyright (c) Blue (Lukas Rieger) <https://bluecolored.de>
 * Copyright (c) contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package de.bluecolored.bluemap.common.rendermanager;

import com.flowpowered.math.vector.Vector2i;
import com.flowpowered.math.vector.Vector2l;
import de.bluecolored.bluemap.common.debug.DebugDump;
import de.bluecolored.bluemap.common.rendermanager.serialization.SerializableRenderTask;
import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.map.BmMap;
import de.bluecolored.bluemap.core.map.MapSettings;
import de.bluecolored.bluemap.core.map.mask.Mask;
import de.bluecolored.bluemap.core.map.renderstate.TileInfoRegion;
import de.bluecolored.bluemap.core.map.renderstate.TileState;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.util.Tristate;
import de.bluecolored.bluemap.core.world.Chunk;
import de.bluecolored.bluemap.core.world.ChunkConsumer;
import lombok.AllArgsConstructor;
import lombok.Getter;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.Comparator;

public final class WorldRegionUpdateTask implements MapRenderTask, SerializableRenderTask<WorldRegionUpdateTask, WorldRegionUpdateTask.Serialized> {

    @Getter private final BmMap map;
    @Getter private final Vector2i regionPos;
    @Getter private final TileUpdateStrategy force;
    private final double workWeight;

    private Grid regionGrid, chunkGrid, tileGrid;
    private Vector2i chunkMin, chunkMax, chunksSize;
    private Vector2i tileMin, tileMax, tileSize;

    private int[] chunkHashes;
    private TileState[] initOldStates;
    private TileState[] nextTileStates;
    private byte[] tileModes;
    private double[] tileWeights;
    private double regionTotalWork;
    private double regionCompletedWork;

    public static final byte MODE_NONE = 0;
    public static final byte MODE_RENDER_3D = 1;
    public static final byte MODE_RENDER_2D_ONLY = 2;
    public static final byte MODE_FAST_DOWNGRADE_KEEP_2D = 3;
    public static final byte MODE_UNRENDER_VOID = 4;
    public static final byte MODE_SKIP_VOID = 5;

    private volatile int nextTileX, nextTileZ;
    private volatile int atWork;
    private volatile boolean completed, cancelled;

    private long regionLastUpdated = -1;

    public WorldRegionUpdateTask(BmMap map, Vector2i regionPos) {
        this(map, regionPos, false);
    }

    public WorldRegionUpdateTask(BmMap map, Vector2i regionPos, boolean force) {
        this(map, regionPos, TileUpdateStrategy.fixed(force));
    }

    public WorldRegionUpdateTask(BmMap map, Vector2i regionPos, TileUpdateStrategy force) {
        this(map, regionPos, force, 1d, -1L);
    }

    public WorldRegionUpdateTask(BmMap map, Vector2i regionPos, TileUpdateStrategy force, double workWeight) {
        this(map, regionPos, force, workWeight, -1L);
    }

    public WorldRegionUpdateTask(BmMap map, Vector2i regionPos, TileUpdateStrategy force, double workWeight, long knownRegionLastUpdated) {
        this.map = map;
        this.regionPos = regionPos;
        this.force = force;
        this.workWeight = Math.max(0d, workWeight);
        this.regionLastUpdated = knownRegionLastUpdated;

        this.nextTileX = 0;
        this.nextTileZ = 0;

        this.atWork = 0;
        this.completed = false;
        this.cancelled = false;
    }

    private synchronized void init() {
        map.ensureMasksBound();
        MapSettings settings = map.getMapSettings();

        this.regionGrid = map.getWorld().getRegionGrid();
        this.chunkGrid = map.getWorld().getChunkGrid();
        this.tileGrid = map.getHiresModelManager().getTileGrid();
        this.chunkMin = regionGrid.getCellMin(regionPos, chunkGrid);
        this.chunkMax = regionGrid.getCellMax(regionPos, chunkGrid);
        this.chunksSize = chunkMax.sub(chunkMin).add(1, 1);
        this.tileMin = regionGrid.getCellMin(regionPos, tileGrid);
        this.tileMax = regionGrid.getCellMax(regionPos, tileGrid);
        this.tileSize = tileMax.sub(tileMin).add(1, 1);

        int tileMaxCount = tileSize.getX() * tileSize.getY();

        // Fast whole-region skip on fresh untouched excluded regions (e.g. direct region updates from watcher)
        if (force == TileUpdateStrategy.FORCE_NONE
                && !map.isCellAnyMaskDelta(regionPos.getX(), regionPos.getY(), regionGrid)
                && map.getMapRegionState().get(regionPos.getX(), regionPos.getY()) <= 0
                && !settings.isCellAnyRendered(regionPos.getX(), regionPos.getY(), regionGrid)) {
            boolean anyHadData = false;
            for (int x = 0; x < tileSize.getX() && !anyHadData; x++) {
                for (int z = 0; z < tileSize.getY(); z++) {
                    TileState st = map.getMapTileState().get(tileMin.getX() + x, tileMin.getY() + z).getState();
                    if (st == TileState.RENDERED || st == TileState.RENDERED_EDGE || st == TileState.LOW_INHABITED_TIME_LOWRES) {
                        anyHadData = true;
                        break;
                    }
                }
            }
            if (!anyHadData) {
                completed = true;
                return;
            }
        }

        // Load chunk-timestamp array from 4 KiB MCA header
        int chunkMaxCount = chunksSize.getX() * chunksSize.getY();
        try {
            chunkHashes = new int[chunkMaxCount];
            map.getWorld().getRegion(regionPos.getX(), regionPos.getY())
                    .iterateAllChunks((ChunkConsumer.ListOnly<Chunk>) (x, z, timestamp) -> {
                        chunkHashes[chunkIndex(x - chunkMin.getX(), z - chunkMin.getY())] = timestamp;
                        map.getWorld().invalidateChunkCache(x, z);
                    });
        } catch (IOException ex) {
            Logger.global.logError("Failed to load chunks for region " + regionPos, ex);
            cancel();
            return;
        }

        // Resolve unified 3-tier tile actions (3D / 2D-only / VOID)
        int tileRenderCount = 0;
        int tileWorkCount = 0;
        initOldStates = new TileState[tileMaxCount];
        nextTileStates = new TileState[tileMaxCount];
        tileModes = new byte[tileMaxCount];
        Mask effectiveLowresMask = settings.getEffectiveLowresMask();

        for (int x = 0; x < tileSize.getX(); x++) {
            for (int z = 0; z < tileSize.getY(); z++) {
                int tx = tileMin.getX() + x;
                int tz = tileMin.getY() + z;
                Vector2i tile = new Vector2i(tx, tz);
                int idx = tileIndex(x, z);

                TileState oldState = map.getMapTileState().get(tx, tz).getState();
                initOldStates[idx] = oldState;
                boolean forced = force.test(oldState);
                boolean chunksChanged = checkChunksHaveChanges(tile);
                boolean hiddenChanged = map.isCellHiddenDelta(tx, tz, tileGrid);
                boolean lowresChanged = map.isCellLowresDelta(tx, tz, tileGrid);

                ResolvedTilePlan plan = resolveTilePlan(
                        settings, effectiveLowresMask, tileGrid, tile, oldState,
                        forced, chunksChanged, hiddenChanged, lowresChanged
                );
                tileModes[idx] = plan.mode();
                nextTileStates[idx] = plan.nextState();

                if (plan.mode() == MODE_RENDER_3D || plan.mode() == MODE_RENDER_2D_ONLY) {
                    tileRenderCount++;
                    tileWorkCount++;
                } else if (plan.mode() != MODE_NONE) {
                    tileWorkCount++;
                }
            }
        }

        if (tileRenderCount == tileMaxCount) {
            map.getWorld().preloadRegionChunks(regionPos.getX(), regionPos.getY());
        } else if (tileRenderCount > 0) {
            boolean[] neededChunks = new boolean[chunkMaxCount];
            int margin = 1;
            for (int x = 0; x < tileSize.getX(); x++) {
                for (int z = 0; z < tileSize.getY(); z++) {
                    int idx = tileIndex(x, z);
                    byte mode = tileModes[idx];
                    if (mode != MODE_RENDER_3D && mode != MODE_RENDER_2D_ONLY) continue;
                    int tx = tileMin.getX() + x, tz = tileMin.getY() + z;
                    int cMinX = Math.max(chunkMin.getX(), tileGrid.getCellMinX(tx, chunkGrid) - margin);
                    int cMaxX = Math.min(chunkMax.getX(), tileGrid.getCellMaxX(tx, chunkGrid) + margin);
                    int cMinZ = Math.max(chunkMin.getY(), tileGrid.getCellMinY(tz, chunkGrid) - margin);
                    int cMaxZ = Math.min(chunkMax.getY(), tileGrid.getCellMaxY(tz, chunkGrid) + margin);
                    for (int cx = cMinX; cx <= cMaxX; cx++) {
                        int dx = cx - chunkMin.getX();
                        for (int cz = cMinZ; cz <= cMaxZ; cz++) {
                            neededChunks[chunkIndex(dx, cz - chunkMin.getY())] = true;
                        }
                    }
                }
            }
            map.getWorld().preloadRegionChunks(regionPos.getX(), regionPos.getY(), cp -> {
                int dx = cp.getX() - chunkMin.getX();
                int dz = cp.getY() - chunkMin.getY();
                return dx >= 0 && dx < chunksSize.getX()
                        && dz >= 0 && dz < chunksSize.getY()
                        && neededChunks[chunkIndex(dx, dz)];
            });
        }

        if (tileWorkCount == 0) {
            completed = true;
            complete();
            return;
        }

        tileWeights = new double[tileMaxCount];
        double totalW = 0d;
        for (int i = 0; i < tileMaxCount; i++) {
            double w = switch (tileModes[i]) {
                case MODE_RENDER_3D -> 1.0d;
                case MODE_RENDER_2D_ONLY -> 0.22d;
                case MODE_FAST_DOWNGRADE_KEEP_2D, MODE_UNRENDER_VOID -> 0.01d;
                default -> 0d;
            };
            tileWeights[i] = w;
            totalW += w;
        }
        regionTotalWork = totalW;
        regionCompletedWork = 0d;
    }

    public record ResolvedTilePlan(byte mode, TileState nextState) {}

    /**
     * Shared 3-tier tile action resolver used identically by live rendering and CLI {@code --dry-run}.
     */
    public static ResolvedTilePlan resolveTilePlan(
            MapSettings settings,
            Mask effectiveLowresMask,
            Grid tileGrid,
            Vector2i tile,
            TileState oldState,
            boolean forced,
            boolean chunksChanged,
            boolean hiddenChanged,
            boolean lowresChanged
    ) {
        int tx = tile.getX();
        int tz = tile.getY();
        boolean wasHires = (oldState == TileState.RENDERED || oldState == TileState.RENDERED_EDGE);
        boolean wasLowresOnly = (oldState == TileState.LOW_INHABITED_TIME_LOWRES);
        boolean hadData = wasHires || wasLowresOnly;
        boolean chunkUnavailable = (oldState == TileState.NOT_GENERATED
                || (oldState == TileState.MISSING_LIGHT && !settings.isIgnoreMissingLightData())
                || oldState == TileState.CHUNK_ERROR);
        boolean completelyHidden = settings.isTileCompletelyHidden(tile, tileGrid);

        boolean want3D = !completelyHidden && settings.isCellHires(tx, tz, tileGrid);
        if (want3D) {
            if (chunkUnavailable && !forced && !chunksChanged) {
                return new ResolvedTilePlan(MODE_NONE, oldState);
            }
            boolean noHiddenEdge = settings.isInsideRenderBoundaries(tile, tileGrid, false);
            TileState target3D = noHiddenEdge ? TileState.RENDERED : TileState.RENDERED_EDGE;
            boolean needsRender = !wasHires
                    || oldState != target3D
                    || oldState == TileState.RENDER_ERROR
                    || forced
                    || chunksChanged
                    || hiddenChanged;
            return new ResolvedTilePlan(needsRender ? MODE_RENDER_3D : MODE_NONE, target3D);
        }

        boolean want2DOnly = !completelyHidden && settings.isCellLowresOnly(tx, tz, tileGrid);
        if (want2DOnly) {
            if (chunkUnavailable && !forced && !chunksChanged) {
                return new ResolvedTilePlan(MODE_NONE, oldState);
            }
            if (wasHires && !forced && !chunksChanged && !hiddenChanged && !lowresChanged) {
                // Only keep existing 128x128 2D pixels without re-rendering if effectiveLowresMask covers 100% of the tile
                Tristate full2DCover = effectiveLowresMask.test(
                        tileGrid.getCellMinX(tx), Integer.MIN_VALUE, tileGrid.getCellMinY(tz),
                        tileGrid.getCellMaxX(tx), Integer.MAX_VALUE, tileGrid.getCellMaxY(tz)
                );
                if (full2DCover == Tristate.TRUE) {
                    return new ResolvedTilePlan(MODE_FAST_DOWNGRADE_KEEP_2D, TileState.LOW_INHABITED_TIME_LOWRES);
                }
            }
            boolean needs2DRender = !wasLowresOnly
                    || oldState == TileState.RENDER_ERROR
                    || forced
                    || chunksChanged
                    || hiddenChanged
                    || lowresChanged;
            return new ResolvedTilePlan(needs2DRender ? MODE_RENDER_2D_ONLY : MODE_NONE, TileState.LOW_INHABITED_TIME_LOWRES);
        }

        // wantVoid (neither 3D nor 2D)
        TileState targetVoid = completelyHidden ? TileState.OUT_OF_BOUNDS : TileState.LOW_INHABITED_TIME;
        if (hadData || (oldState == TileState.OUT_OF_BOUNDS && (hiddenChanged || lowresChanged))) {
            return new ResolvedTilePlan(MODE_UNRENDER_VOID, targetVoid);
        }
        if (oldState != targetVoid && oldState != TileState.UNKNOWN) {
            return new ResolvedTilePlan(MODE_SKIP_VOID, targetVoid);
        }
        return new ResolvedTilePlan(MODE_NONE, oldState == TileState.UNKNOWN ? TileState.UNKNOWN : targetVoid);
    }

    @Override
    public void doWork() {
        if (cancelled || completed) return;

        int tileX, tileZ;

        synchronized (this) {
            if (cancelled || completed) return;

            tileX = nextTileX;
            tileZ = nextTileZ;

            if (tileX == 0 && tileZ == 0) {
                init();
                if (cancelled || completed) return;
            }

            nextTileX = tileX + 1;
            if (nextTileX >= tileSize.getX()) {
                nextTileZ = tileZ + 1;
                nextTileX = 0;
            }
            if (nextTileZ >= tileSize.getY()) {
                completed = true;
            }

            this.atWork++;
        }

        processTile(tileX, tileZ);

        synchronized (this) {
            if (tileWeights != null) {
                int idx = tileIndex(tileX, tileZ);
                if (idx >= 0 && idx < tileWeights.length) {
                    regionCompletedWork += tileWeights[idx];
                }
            }
            this.atWork--;

            if (atWork <= 0 && completed && !cancelled) {
                complete();
            }
        }
    }

    private void processTile(int x, int z) {
        Vector2i tile = new Vector2i(tileMin.getX() + x, tileMin.getY() + z);
        int idx = tileIndex(x, z);
        byte mode = tileModes[idx];
        if (mode == MODE_NONE) return;

        TileState plannedState = nextTileStates[idx];
        TileState expectedOldState = initOldStates[idx];

        synchronized (map.tileLock(tile.getX(), tile.getY())) {
            TileState oldState = map.getMapTileState().get(tile.getX(), tile.getY()).getState();
            if (oldState != expectedOldState) {
                MapSettings settings = map.getMapSettings();
                ResolvedTilePlan refreshed = resolveTilePlan(
                        settings,
                        settings.getEffectiveLowresMask(),
                        tileGrid,
                        tile,
                        oldState,
                        force.test(oldState),
                        checkChunksHaveChanges(tile),
                        map.isCellHiddenDelta(tile.getX(), tile.getY(), tileGrid),
                        map.isCellLowresDelta(tile.getX(), tile.getY(), tileGrid)
                );
                mode = refreshed.mode();
                plannedState = refreshed.nextState();
                if (mode == MODE_NONE) return;
            }

            TileState resultState = TileState.RENDER_ERROR;
            boolean hadRenderedData = (oldState == TileState.RENDERED
                    || oldState == TileState.RENDERED_EDGE
                    || oldState == TileState.LOW_INHABITED_TIME_LOWRES);

            try {
                switch (mode) {
                    case MODE_RENDER_3D -> {
                        TileState failedState = checkChunksGeneratedAndLit(tile);
                        if (failedState != null) {
                            if (hadRenderedData) {
                                map.unrenderTile(tile);
                            } else {
                                map.getHiresModelManager().deleteHiresTile(tile);
                            }
                            resultState = failedState;
                        } else {
                            map.renderTile(tile);
                            resultState = plannedState;
                        }
                    }
                    case MODE_RENDER_2D_ONLY -> {
                        TileState failedState = checkChunksGeneratedAndLit(tile);
                        if (failedState != null) {
                            if (hadRenderedData) {
                                map.unrenderTile(tile);
                            } else {
                                map.getHiresModelManager().deleteHiresTile(tile);
                            }
                            resultState = failedState;
                        } else {
                            map.renderLowresOnly(tile);
                            resultState = TileState.LOW_INHABITED_TIME_LOWRES;
                        }
                    }
                    case MODE_FAST_DOWNGRADE_KEEP_2D -> {
                        map.getHiresModelManager().deleteHiresTile(tile);
                        resultState = TileState.LOW_INHABITED_TIME_LOWRES;
                    }
                    case MODE_UNRENDER_VOID -> {
                        map.unrenderTile(tile);
                        resultState = plannedState;
                    }
                    case MODE_SKIP_VOID -> {
                        resultState = plannedState;
                    }
                    default -> resultState = plannedState;
                }
            } catch (Exception ex) {
                Logger.global.logError("Error while processing map-tile " + tile + " for map '" + map.getId() + "'", ex);
            } finally {
                map.getMapTileState().set(tile.getX(), tile.getY(), new TileInfoRegion.TileInfo(
                        (int) (System.currentTimeMillis() / 1000),
                        resultState
                ));
            }
        }
    }

    private synchronized void complete() {
        if (chunkHashes != null) {
            for (int x = 0; x < chunksSize.getX(); x++) {
                for (int z = 0; z < chunksSize.getY(); z++) {
                    int hash = chunkHashes[chunkIndex(x, z)];
                    map.getMapChunkState().set(chunkMin.getX() + x, chunkMin.getY() + z, hash);
                }
            }
            chunkHashes = null;
        }

        if (map.getWorld().getRegion(regionPos.getX(), regionPos.getY()).exists()) {
            map.getMapRegionState().set(regionPos.getX(), regionPos.getY(), (int) (System.currentTimeMillis() / 1000));
        } else {
            map.getMapRegionState().delete(regionPos.getX(), regionPos.getY());
        }

        initOldStates = null;
        nextTileStates = null;
        tileModes = null;
        tileWeights = null;

        map.saveDebounced();
    }

    @Override
    @DebugDump
    public synchronized boolean hasMoreWork() {
        return !completed && !cancelled;
    }

    @Override
    public double estimateWorkWeight() {
        return workWeight;
    }

    @Override
    @DebugDump
    public synchronized double estimateProgress() {
        if (completed) return 1d;
        if (tileSize == null || tileWeights == null) return 0d;
        if (regionTotalWork <= 0d) return 1d;
        return Math.clamp(regionCompletedWork / regionTotalWork, 0d, 1d);
    }

    @Override
    public void cancel() {
        this.cancelled = true;
    }

    @Override
    public String getDescription() {
        return "updating region %s".formatted(regionPos);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        WorldRegionUpdateTask that = (WorldRegionUpdateTask) o;
        return force == that.force && map.getId().equals(that.map.getId()) && regionPos.equals(that.regionPos);
    }

    @Override
    public int hashCode() {
        return regionPos.hashCode();
    }

    private int chunkIndex(int x, int z) {
        return z * chunksSize.getX() + x;
    }

    private int tileIndex(int x, int z) {
        return z * tileSize.getX() + x;
    }

    private boolean checkChunksHaveChanges(Vector2i tile) {
        int minX = tileGrid.getCellMinX(tile.getX(), chunkGrid),
            maxX = tileGrid.getCellMaxX(tile.getX(), chunkGrid),
            minZ = tileGrid.getCellMinY(tile.getY(), chunkGrid),
            maxZ = tileGrid.getCellMaxY(tile.getY(), chunkGrid);

        for (int chunkX = minX; chunkX <= maxX; chunkX++) {
            for (int chunkZ = minZ; chunkZ <= maxZ; chunkZ++) {
                int dx = chunkX - chunkMin.getX();
                int dz = chunkZ - chunkMin.getY();
                if (chunkX >= chunkMin.getX() && chunkX <= chunkMax.getX()
                        && chunkZ >= chunkMin.getY() && chunkZ <= chunkMax.getY()) {
                    int hash = chunkHashes[chunkIndex(dx, dz)];
                    int lastHash = map.getMapChunkState().get(chunkX, chunkZ);
                    if (lastHash != hash) return true;
                }
            }
        }
        return false;
    }

    private @Nullable TileState checkChunksGeneratedAndLit(Vector2i tile) {
        boolean chunksAreGenerated = false;
        boolean requireLight = !map.getMapSettings().isIgnoreMissingLightData();

        int minX = tileGrid.getCellMinX(tile.getX(), chunkGrid),
            maxX = tileGrid.getCellMaxX(tile.getX(), chunkGrid),
            minZ = tileGrid.getCellMinY(tile.getY(), chunkGrid),
            maxZ = tileGrid.getCellMaxY(tile.getY(), chunkGrid);

        for (int chunkX = minX; chunkX <= maxX; chunkX++) {
            for (int chunkZ = minZ; chunkZ <= maxZ; chunkZ++) {
                Chunk chunk = map.getWorld().getChunk(chunkX, chunkZ);
                if (chunk == Chunk.ERRORED_CHUNK) return TileState.CHUNK_ERROR;
                if (requireLight) {
                    if (!chunk.isGenerated()) return TileState.NOT_GENERATED;
                    if (!chunk.hasLightData()) return TileState.MISSING_LIGHT;
                }
                if (chunk.isGenerated()) chunksAreGenerated = true;
            }
        }

        return chunksAreGenerated ? null : TileState.NOT_GENERATED;
    }

    private long getRegionLastUpdated() {
        if (regionLastUpdated == -1) {
            Vector2i regionPos = getRegionPos();
            regionLastUpdated = map.getMapRegionState().get(regionPos.getX(), regionPos.getY());
        }
        return regionLastUpdated;
    }

    public static Comparator<WorldRegionUpdateTask> regionLastUpdatedComparator(final Comparator<WorldRegionUpdateTask> fallbackComparator) {
        return (task1, task2) -> {
            long task1Modified = task1.getRegionLastUpdated();
            long task2Modified = task2.getRegionLastUpdated();
            return task1Modified != task2Modified ?
                    Long.signum(task1Modified - task2Modified) :
                    fallbackComparator.compare(task1, task2);
        };
    }

    public static Comparator<WorldRegionUpdateTask> defaultComparator(final Vector2i centerRegion) {
        return (task1, task2) -> {
            Vector2l task1Rel = new Vector2l(task1.regionPos.getX() - centerRegion.getX(), task1.regionPos.getY() - centerRegion.getY());
            Vector2l task2Rel = new Vector2l(task2.regionPos.getX() - centerRegion.getX(), task2.regionPos.getY() - centerRegion.getY());
            return compareVec2L(task1Rel, task2Rel);
        };
    }

    private static int compareVec2L(Vector2l v1, Vector2l v2) {
        return Long.signum(v1.lengthSquared() - v2.lengthSquared());
    }

    @Override
    public Serialized serialize() {
        return new Serialized(map, regionPos, force, workWeight);
    }

    @AllArgsConstructor
    public static class Serialized implements SerializableRenderTask.Serialized<WorldRegionUpdateTask> {

        private BmMap map;
        private Vector2i regionPos;
        private TileUpdateStrategy force;
        private double workWeight;

        public WorldRegionUpdateTask deserialize() {
            return new WorldRegionUpdateTask(map, regionPos, force, workWeight <= 0d ? 1d : workWeight);
        }

    }

}
