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
import de.bluecolored.bluemap.core.map.ActivityMaskScanner;
import de.bluecolored.bluemap.core.map.BmMap;
import de.bluecolored.bluemap.core.map.renderstate.TileActionResolver.ActionAndNextState;
import de.bluecolored.bluemap.core.map.renderstate.TileActionResolver.BoundsSituation;
import de.bluecolored.bluemap.core.map.renderstate.TileInfoRegion;
import de.bluecolored.bluemap.core.map.renderstate.TileState;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.world.Chunk;
import de.bluecolored.bluemap.core.world.ChunkConsumer;
import lombok.AllArgsConstructor;
import lombok.Getter;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.Comparator;

import static de.bluecolored.bluemap.core.map.renderstate.TileActionResolver.Action.DELETE;
import static de.bluecolored.bluemap.core.map.renderstate.TileActionResolver.Action.NONE;
import static de.bluecolored.bluemap.core.map.renderstate.TileActionResolver.Action.RENDER;

public final class WorldRegionUpdateTask implements MapRenderTask, SerializableRenderTask<WorldRegionUpdateTask, WorldRegionUpdateTask.Serialized> {

    @Getter private final BmMap map;
    @Getter private final Vector2i regionPos;
    @Getter private final TileUpdateStrategy force;
    private final double workWeight;

    private Grid regionGrid, chunkGrid, tileGrid;
    private Vector2i chunkMin, chunkMax, chunksSize;
    private Vector2i tileMin, tileMax, tileSize;

    private int[] chunkHashes;
    private ActionAndNextState[] tileActions;
    private TileState[] oldTileStates;
    private byte[] tileModes; // 0=normal, 1=renderLowresOnly, 2=fastDowngradeKeepLowres, 3=fastDowngradeVoid, 4=fastSkipVoid
    private double[] tileWeights;
    private double regionTotalWork;
    private double regionCompletedWork;

    private static final byte MODE_NORMAL = 0;
    private static final byte MODE_LOWRES_ONLY = 1;
    private static final byte MODE_FAST_DOWNGRADE_KEEP_LOWRES = 2;
    private static final byte MODE_FAST_DOWNGRADE_VOID = 3;
    private static final byte MODE_FAST_SKIP_VOID = 4;

    private volatile int nextTileX, nextTileZ;
    private volatile int atWork;
    private volatile boolean completed, cancelled;

    // lazy cache of the last-updated timestamp for faster sorting
    private long regionLastUpdated = -1;

    public WorldRegionUpdateTask(BmMap map, Vector2i regionPos) {
        this(map, regionPos, false);
    }

    public WorldRegionUpdateTask(BmMap map, Vector2i regionPos, boolean force) {
        this(map, regionPos, TileUpdateStrategy.fixed(force));
    }

    public WorldRegionUpdateTask(BmMap map, Vector2i regionPos, TileUpdateStrategy force) {
        this(map, regionPos, force, 1d);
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

        // calculate bounds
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
        ActivityMaskScanner activityMask = map.getActivityMask();
        boolean wantFill = map.getMapSettings().isLowresFillMasked();

        // Fast whole-region skip on fresh untouched inactive regions (!wantFill)
        // (avoids opening/seeking 50,000+ inactive .mca files on mechanical HDDs while preserving
        //  region.exists() cleanup for previously tracked regions on incremental updates!)
        if (activityMask != null && !wantFill
                && force == TileUpdateStrategy.FORCE_NONE
                && !map.isCellHiddenDelta(regionPos.getX(), regionPos.getY(), regionGrid)
                && map.getMapRegionState().get(regionPos.getX(), regionPos.getY()) <= 0) {
            boolean anyRegionWork = false;
            for (int x = 0; x < tileSize.getX() && !anyRegionWork; x++) {
                for (int z = 0; z < tileSize.getY(); z++) {
                    int tx = tileMin.getX() + x, tz = tileMin.getY() + z;
                    TileState oldState = map.getMapTileState().get(tx, tz).getState();
                    boolean hadData = (oldState == TileState.RENDERED
                            || oldState == TileState.RENDERED_EDGE
                            || oldState == TileState.LOW_INHABITED_TIME_LOWRES);
                    if (hadData) {
                        anyRegionWork = true;
                        break;
                    }
                    BoundsSituation bounds = checkTileBounds(new Vector2i(tx, tz));
                    if (bounds != BoundsSituation.OUTSIDE && activityMask.isTileActive(tx, tz, tileGrid, chunkGrid)) {
                        anyRegionWork = true;
                        break;
                    }
                }
            }
            if (!anyRegionWork) {
                int nowSec = (int) (System.currentTimeMillis() / 1000);
                for (int x = 0; x < tileSize.getX(); x++) {
                    for (int z = 0; z < tileSize.getY(); z++) {
                        int tx = tileMin.getX() + x, tz = tileMin.getY() + z;
                        TileState oldState = map.getMapTileState().get(tx, tz).getState();
                        BoundsSituation bounds = checkTileBounds(new Vector2i(tx, tz));
                        TileState target = (bounds == BoundsSituation.OUTSIDE)
                                ? TileState.OUT_OF_BOUNDS
                                : TileState.LOW_INHABITED_TIME;
                        if (oldState != target) {
                            map.getMapTileState().set(tx, tz, new TileInfoRegion.TileInfo(nowSec, target));
                        }
                    }
                }
                map.getMapRegionState().set(regionPos.getX(), regionPos.getY(), nowSec);
                map.saveDebounced();
                completed = true;
                return;
            }
        }

        // load chunk-hash array
        int chunkMaxCount = chunksSize.getX() * chunksSize.getY();
        try {
            chunkHashes = new int[chunkMaxCount];
            map.getWorld().getRegion(regionPos.getX(), regionPos.getY())
                    .iterateAllChunks( (ChunkConsumer.ListOnly<Chunk>) (x, z, timestamp) -> {
                        chunkHashes[chunkIndex(
                                x - chunkMin.getX(),
                                z - chunkMin.getY()
                        )] = timestamp;
                        map.getWorld().invalidateChunkCache(x, z);
                    });
        } catch (IOException ex) {
            Logger.global.logError("Failed to load chunks for region " + regionPos, ex);
            cancel();
        }

        // check tile actions & bidirectional 3-tier transitions (fill=false <-> fill=true <-> Full 3D)
        int tileRenderCount = 0;
        int tileWorkCount = 0;
        tileActions = new ActionAndNextState[tileMaxCount];
        oldTileStates = new TileState[tileMaxCount];
        tileModes = new byte[tileMaxCount];

        for (int x = 0; x < tileSize.getX(); x++) {
            for (int z = 0; z < tileSize.getY(); z++) {
                Vector2i tile = new Vector2i(tileMin.getX() + x, tileMin.getY() + z);
                TileState oldState = map.getMapTileState().get(tile.getX(), tile.getY()).getState();
                boolean forced = force.test(oldState);
                boolean chunksChanged = checkChunksHaveChanges(tile);
                boolean completelyHidden = map.getMapSettings().isTileCompletelyHidden(tile, tileGrid);
                boolean hiddenChanged = map.isCellHiddenDelta(tile.getX(), tile.getY(), tileGrid);
                boolean changed = forced || chunksChanged || hiddenChanged;
                BoundsSituation bounds = completelyHidden ? BoundsSituation.OUTSIDE : checkTileBounds(tile);

                int tileIndex = tileIndex(x, z);
                oldTileStates[tileIndex] = oldState;
                tileModes[tileIndex] = MODE_NORMAL;
                tileActions[tileIndex] = oldState.findActionAndNextState(changed, bounds);

                if (bounds == BoundsSituation.OUTSIDE) {
                    if (tileActions[tileIndex].action() == NONE
                            && (hiddenChanged || (wantFill && !completelyHidden && forced))) {
                        tileActions[tileIndex] = new ActionAndNextState(DELETE, TileState.OUT_OF_BOUNDS);
                    }
                } else {
                    boolean maskAllowsHires = (activityMask == null || activityMask.isTileActive(tile.getX(), tile.getY(), tileGrid, chunkGrid));
                    boolean wasHires = (oldState == TileState.RENDERED || oldState == TileState.RENDERED_EDGE);
                    boolean wasLowresOnly = (oldState == TileState.LOW_INHABITED_TIME_LOWRES);
                    boolean wasVoid = (oldState == TileState.LOW_INHABITED_TIME);

                    if (maskAllowsHires && (wasLowresOnly || wasVoid)) {
                        // Upgrade to Full 3D hires
                        TileState next = (bounds == BoundsSituation.INSIDE) ? TileState.RENDERED : TileState.RENDERED_EDGE;
                        tileActions[tileIndex] = new ActionAndNextState(RENDER, next);
                    } else if (!maskAllowsHires && wantFill) {
                        if (wasHires && !changed) {
                            tileModes[tileIndex] = MODE_FAST_DOWNGRADE_KEEP_LOWRES;
                            tileWorkCount++;
                            continue;
                        } else if (!wasLowresOnly || changed) {
                            tileModes[tileIndex] = MODE_LOWRES_ONLY;
                            tileRenderCount++;
                            tileWorkCount++;
                            continue;
                        } else {
                            tileActions[tileIndex] = new ActionAndNextState(NONE, TileState.LOW_INHABITED_TIME_LOWRES);
                            continue;
                        }
                    } else if (!maskAllowsHires && !wantFill) {
                        if (wasHires || wasLowresOnly) {
                            // Downgrade Full 3D / lowres-only -> clean void (0 chunk reads!)
                            tileModes[tileIndex] = MODE_FAST_DOWNGRADE_VOID;
                            tileWorkCount++;
                        } else if (!wasVoid) {
                            // Fresh inactive tile -> mark LOW_INHABITED_TIME without loading chunks or deleting non-existent files!
                            tileModes[tileIndex] = MODE_FAST_SKIP_VOID;
                            tileWorkCount++;
                        } else {
                            tileActions[tileIndex] = new ActionAndNextState(NONE, TileState.LOW_INHABITED_TIME);
                        }
                        continue;
                    }
                }

                if (tileActions[tileIndex].action() == RENDER) {
                    tileRenderCount++;
                    tileWorkCount++;
                } else if (tileActions[tileIndex].action() == DELETE) {
                    tileWorkCount++;
                }
            }
        }

        if (tileRenderCount == tileMaxCount
                || (tileRenderCount >= tileMaxCount * 0.75 && (activityMask == null || wantFill))) {
            map.getWorld().preloadRegionChunks(regionPos.getX(), regionPos.getY());
        } else if (tileRenderCount > 0) {
            boolean[] neededChunks = new boolean[chunkMaxCount];
            int margin = Math.max(1, map.getMapSettings().getMinInhabitedTimeRadius());
            for (int x = 0; x < tileSize.getX(); x++) {
                for (int z = 0; z < tileSize.getY(); z++) {
                    int idx = tileIndex(x, z);
                    byte mode = tileModes[idx];
                    ActionAndNextState action = tileActions[idx];
                    int tx = tileMin.getX() + x, tz = tileMin.getY() + z;
                    boolean completelyHidden = map.getMapSettings().isTileCompletelyHidden(new Vector2i(tx, tz), tileGrid);
                    boolean needsChunks = (mode == MODE_LOWRES_ONLY)
                            || (mode == MODE_NORMAL && action != null && (action.action() == RENDER
                            || (wantFill && !completelyHidden && action.action() == DELETE && action.state() == TileState.OUT_OF_BOUNDS)));
                    if (!needsChunks) continue;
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
            byte m = tileModes[i];
            ActionAndNextState a = tileActions[i];
            double w = 0d;
            if (m == MODE_LOWRES_ONLY) {
                w = 0.22d;
            } else if (m == MODE_FAST_DOWNGRADE_KEEP_LOWRES || m == MODE_FAST_DOWNGRADE_VOID) {
                w = 0.01d;
            } else if (m == MODE_NORMAL && a != null) {
                if (a.action() == RENDER) {
                    w = 1.0d;
                } else if (a.action() == DELETE) {
                    w = wantFill ? 0.22d : 0.01d;
                }
            }
            tileWeights[i] = w;
            totalW += w;
        }
        regionTotalWork = totalW;
        regionCompletedWork = 0d;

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
        ActionAndNextState action = tileActions[idx];
        TileState oldState = oldTileStates[idx];
        byte mode = tileModes[idx];
        TileState resultState = TileState.RENDER_ERROR;

        boolean hadRenderedData = (oldState == TileState.RENDERED
                || oldState == TileState.RENDERED_EDGE
                || oldState == TileState.LOW_INHABITED_TIME_LOWRES);

        try {
            if (mode == MODE_LOWRES_ONLY) {
                map.getHiresModelManager().deleteHiresTile(tile);
                map.renderLowresOnly(tile);
                resultState = TileState.LOW_INHABITED_TIME_LOWRES;
            } else if (mode == MODE_FAST_DOWNGRADE_KEEP_LOWRES) {
                map.getHiresModelManager().deleteHiresTile(tile);
                resultState = TileState.LOW_INHABITED_TIME_LOWRES;
            } else if (mode == MODE_FAST_DOWNGRADE_VOID) {
                map.unrenderTile(tile);
                resultState = TileState.LOW_INHABITED_TIME;
            } else if (mode == MODE_FAST_SKIP_VOID) {
                resultState = TileState.LOW_INHABITED_TIME;
            } else {
                resultState = switch (action.action()) {

                    case NONE -> action.state();

                    case RENDER -> {
                        TileState failedState = checkTileRenderPreconditions(tile);
                        if (failedState != null){
                            if (failedState == TileState.LOW_INHABITED_TIME && map.getMapSettings().isLowresFillMasked()) {
                                map.getHiresModelManager().deleteHiresTile(tile);
                                map.renderLowresOnly(tile);
                                yield TileState.LOW_INHABITED_TIME_LOWRES;
                            } else {
                                if (hadRenderedData) {
                                    map.unrenderTile(tile);
                                } else {
                                    map.getHiresModelManager().deleteHiresTile(tile);
                                }
                                yield failedState;
                            }
                        }

                        map.renderTile(tile);
                        yield action.state();
                    }

                    case DELETE -> {
                        boolean completelyHidden = map.getMapSettings().isTileCompletelyHidden(tile, tileGrid);
                        boolean hiddenChanged = map.isCellHiddenDelta(tile.getX(), tile.getY(), tileGrid);
                        if (!completelyHidden
                                && map.getMapSettings().isLowresFillMasked()
                                && action.state() == TileState.OUT_OF_BOUNDS
                                && hasGeneratedLightChunks(tile)) {
                            map.getHiresModelManager().deleteHiresTile(tile);
                            map.renderLowresOnly(tile);
                        } else if (hadRenderedData || (oldState == TileState.OUT_OF_BOUNDS && hiddenChanged)) {
                            map.unrenderTile(tile);
                        } else {
                            map.getHiresModelManager().deleteHiresTile(tile);
                        }
                        yield action.state();
                    }

                };
            }

        } catch (Exception ex) {

            Logger.global.logError("Error while processing map-tile " + tile + " for map '" + map.getId() + "'", ex);

        } finally {

            // mark tile with new state
            map.getMapTileState().set(tile.getX(), tile.getY(), new TileInfoRegion.TileInfo(
                    (int) (System.currentTimeMillis() / 1000),
                    resultState
            ));

        }

    }

    private synchronized void complete() {

        // save chunk-hashes
        if (chunkHashes != null) {
            for (int x = 0; x < chunksSize.getX(); x++) {
                for (int z = 0; z < chunksSize.getY(); z++) {
                    int hash = chunkHashes[chunkIndex(x, z)];
                    map.getMapChunkState().set(chunkMin.getX() + x, chunkMin.getY() + z, hash);
                }
            }
            chunkHashes = null;
        }

        // update region last updated time
        if (map.getWorld().getRegion(regionPos.getX(), regionPos.getY()).exists()) {
            map.getMapRegionState().set(regionPos.getX(), regionPos.getY(), (int) (System.currentTimeMillis() / 1000));
        } else {
            map.getMapRegionState().delete(regionPos.getX(), regionPos.getY());
        }

        // clear tile-actions
        tileActions = null;
        oldTileStates = null;
        tileModes = null;
        tileWeights = null;

        // request a (debounced) map save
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
        int     minX = tileGrid.getCellMinX(tile.getX(), chunkGrid),
                maxX = tileGrid.getCellMaxX(tile.getX(), chunkGrid),
                minZ = tileGrid.getCellMinY(tile.getY(), chunkGrid),
                maxZ = tileGrid.getCellMaxY(tile.getY(), chunkGrid);

        for (int chunkX = minX; chunkX <= maxX; chunkX++) {
            for (int chunkZ = minZ; chunkZ <= maxZ; chunkZ++) {
                int dx = chunkX - chunkMin.getX();
                int dz = chunkZ - chunkMin.getY();

                // only check hash for chunks inside the current region
                if (
                        chunkX >= chunkMin.getX() && chunkX <= chunkMax.getX() &&
                        chunkZ >= chunkMin.getY() && chunkZ <= chunkMax.getY()
                ) {
                    int hash = chunkHashes[chunkIndex(dx, dz)];
                    int lastHash = map.getMapChunkState().get(chunkX, chunkZ);

                    if (lastHash != hash) return true;
                }
            }
        }

        return false;
    }

    private BoundsSituation checkTileBounds(Vector2i tile) {
        boolean isInsideBounds = map.getMapSettings().isInsideRenderBoundaries(tile, tileGrid, true);
        if (!isInsideBounds) return BoundsSituation.OUTSIDE;

        boolean isFullyInsideBounds = map.getMapSettings().isInsideRenderBoundaries(tile, tileGrid, false);
        return isFullyInsideBounds ? BoundsSituation.INSIDE : BoundsSituation.EDGE;
    }

    private boolean hasGeneratedLightChunks(Vector2i tile) {
        boolean requireLight = !map.getMapSettings().isIgnoreMissingLightData();
        boolean anyGenerated = false;
        int minX = tileGrid.getCellMinX(tile.getX(), chunkGrid),
            maxX = tileGrid.getCellMaxX(tile.getX(), chunkGrid),
            minZ = tileGrid.getCellMinY(tile.getY(), chunkGrid),
            maxZ = tileGrid.getCellMaxY(tile.getY(), chunkGrid);
        for (int cx = minX; cx <= maxX; cx++) {
            for (int cz = minZ; cz <= maxZ; cz++) {
                Chunk chunk = map.getWorld().getChunk(cx, cz);
                if (chunk == Chunk.ERRORED_CHUNK) return false;
                if (requireLight && (!chunk.isGenerated() || !chunk.hasLightData())) return false;
                if (chunk.isGenerated()) anyGenerated = true;
            }
        }
        return anyGenerated;
    }

    private @Nullable TileState checkTileRenderPreconditions(Vector2i tile) {
        ActivityMaskScanner activityMask = map.getActivityMask();
        if (activityMask != null && !activityMask.isTileActive(tile.getX(), tile.getY(), tileGrid, chunkGrid)) {
            if (!map.getMapSettings().isLowresFillMasked()) {
                return TileState.LOW_INHABITED_TIME;
            }
            return hasGeneratedLightChunks(tile) ? TileState.LOW_INHABITED_TIME : TileState.NOT_GENERATED;
        }

        boolean chunksAreGenerated = false;
        boolean chunksAreInhabited = false;

        long minInhabitedTime = map.getMapSettings().getMinInhabitedTime();
        int minInhabitedTimeRadius = map.getMapSettings().getMinInhabitedTimeRadius();
        boolean requireLight = !map.getMapSettings().isIgnoreMissingLightData();

        int     minX = tileGrid.getCellMinX(tile.getX(), chunkGrid),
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
                if (chunk.getInhabitedTime() >= minInhabitedTime) chunksAreInhabited = true;
            }
        }

        if (!chunksAreGenerated) return TileState.NOT_GENERATED;

        // second pass for increased inhabited-time-radius
        if (!chunksAreInhabited && minInhabitedTimeRadius > 0) {
            inhabitedRadiusCheck:
            for (int chunkX = minX - minInhabitedTimeRadius; chunkX <= maxX + minInhabitedTimeRadius; chunkX++) {
                for (int chunkZ = minZ - minInhabitedTimeRadius; chunkZ <= maxZ + minInhabitedTimeRadius; chunkZ++) {
                    Chunk chunk = map.getWorld().getChunk(chunkX, chunkZ);
                    if (chunk.getInhabitedTime() >= minInhabitedTime) {
                        chunksAreInhabited = true;
                        break inhabitedRadiusCheck;
                    }
                }
            }
        }

        if (!chunksAreInhabited) return TileState.LOW_INHABITED_TIME;
        return null;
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
            // use long to compare to avoid overflow (comparison uses distanceSquared)
            Vector2l task1Rel = new Vector2l(task1.regionPos.getX() - centerRegion.getX(), task1.regionPos.getY() - centerRegion.getY());
            Vector2l task2Rel = new Vector2l(task2.regionPos.getX() - centerRegion.getX(), task2.regionPos.getY() - centerRegion.getY());
            return compareVec2L(task1Rel, task2Rel);
        };
    }

    /**
     * Comparison method that doesn't overflow that easily
     */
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
