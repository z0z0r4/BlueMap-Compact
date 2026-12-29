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
import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.map.ActivityMaskScanner;
import de.bluecolored.bluemap.core.map.BmMap;
import de.bluecolored.bluemap.core.map.renderstate.TileInfoRegion;
import de.bluecolored.bluemap.core.map.renderstate.TileState;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.world.World;
import lombok.Builder;
import lombok.Getter;
import lombok.NonNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

public class MapUpdatePreparationTask implements MapRenderTask {

    @Getter private final BmMap map;
    private final @Nullable Vector2i center;
    private final @Nullable Integer radius;
    private final TileUpdateStrategy force;
    private final Consumer<MapUpdateTask> taskConsumer;

    private volatile boolean hasMoreWork, completed, cancelled;
    private volatile boolean scanningActivityMask;
    private volatile int phaseDoneRegions, phaseTotalRegions;
    private volatile double progress;

    @Builder
    protected MapUpdatePreparationTask(
            @NonNull BmMap map,
            @Nullable Vector2i center,
            @Nullable Integer radius,
            TileUpdateStrategy force,
            @NonNull Consumer<MapUpdateTask> taskConsumer
    ) {
        this.map = map;
        this.center = center;
        this.radius = radius;
        this.force = force != null ? force : TileUpdateStrategy.FORCE_NONE;
        this.taskConsumer = taskConsumer;
        this.hasMoreWork = true;
    }

    @Override
    public void doWork() {
        synchronized (this) {
            if (!hasMoreWork) return;
            hasMoreWork = false;
        }
        try {
            if (cancelled) return;

            // do work
            boolean fullMapScope = (center == null || radius == null || radius < 0);
            Collection<Vector2i> regions = findRegions();
            if (regions == null) return;
            if (regions.isEmpty()) {
                if (fullMapScope && map.hasHiddenDelta()) {
                    map.commitHiddenMaskState();
                    map.save();
                }
                return;
            }

            Collection<RenderTask> tasks = createTasks(regions, fullMapScope);
            MapUpdateTask mapUpdateTask = new MapUpdateTask(map, tasks);

            if (cancelled) return;

            // return created task
            taskConsumer.accept(mapUpdateTask);
        } finally {
            this.scanningActivityMask = false;
            this.completed = true;
        }
    }

    @Override
    public boolean hasMoreWork() {
        return hasMoreWork && !cancelled;
    }

    @Override
    public double estimateProgress() {
        if (completed) return 1d;
        return progress;
    }

    @Override
    public void cancel() {
        cancelled = true;
    }

    @Override
    public String getDescription() {
        int total = this.phaseTotalRegions;
        if (this.scanningActivityMask && total > 0) {
            return "scanning activity mask for map '%s' (%d/%d regions)".formatted(
                    map.getId(), this.phaseDoneRegions, total
            );
        }
        if (total > 0 && !completed) {
            return "preparing map '%s' update (%d/%d regions)".formatted(
                    map.getId(), this.phaseDoneRegions, total
            );
        }
        return "preparing map '%s' update".formatted(map.getId());
    }

    private Collection<RenderTask> createTasks(Collection<Vector2i> regions, boolean commitHiddenMasks) {
        boolean activityEnabled = map.getMapSettings().isActivityMaskEnabled();
        this.scanningActivityMask = activityEnabled;
        this.progress = 0d;
        ActivityMaskScanner activityMask = map.getActivityMask((done, total) -> {
            this.phaseDoneRegions = done;
            this.phaseTotalRegions = total;
            if (total > 0) {
                this.progress = Math.clamp(done / (double) total, 0d, 1d);
            }
        });
        this.scanningActivityMask = false;

        boolean wantFill = map.getMapSettings().isLowresFillMasked();
        boolean canPreExcludeInactive = (activityMask != null && !wantFill && force == TileUpdateStrategy.FORCE_NONE);
        Grid regionGrid = map.getWorld().getRegionGrid();
        Grid chunkGrid = map.getWorld().getChunkGrid();
        Grid tileGrid = map.getHiresModelManager().getTileGrid();

        // Sort regions by CellStorage cell locality ((rx>>6, rz>>6) -> (rx>>3, rz>>3) -> (rx, rz))
        // so MapRegionState & MapTileState cells are read sequentially once instead of thrashing LRU cache!
        ArrayList<Vector2i> sortedRegions = new ArrayList<>(regions);
        sortedRegions.sort((a, b) -> {
            int arx6 = a.getX() >> 6, brx6 = b.getX() >> 6;
            if (arx6 != brx6) return Integer.compare(arx6, brx6);
            int arz6 = a.getY() >> 6, brz6 = b.getY() >> 6;
            if (arz6 != brz6) return Integer.compare(arz6, brz6);
            int arx3 = a.getX() >> 3, brx3 = b.getX() >> 3;
            if (arx3 != brx3) return Integer.compare(arx3, brx3);
            int arz3 = a.getY() >> 3, brz3 = b.getY() >> 3;
            if (arz3 != brz3) return Integer.compare(arz3, brz3);
            int cx = Integer.compare(a.getX(), b.getX());
            return cx != 0 ? cx : Integer.compare(a.getY(), b.getY());
        });

        int totalRegions = sortedRegions.size();
        this.phaseTotalRegions = totalRegions;
        this.phaseDoneRegions = 0;
        this.progress = 0d;

        ArrayList<WorldRegionUpdateTask> regionTasks = new ArrayList<>(totalRegions);
        int preExcludedRegions = 0;

        for (int rIdx = 0; rIdx < totalRegions; rIdx++) {
            Vector2i region = sortedRegions.get(rIdx);
            long regionLastUpdated = map.getMapRegionState().get(region.getX(), region.getY());
            Vector2i tileMin = regionGrid.getCellMin(region, tileGrid);
            Vector2i tileMax = regionGrid.getCellMax(region, tileGrid);
            boolean anyRegionWork = !canPreExcludeInactive;
            double regionWork = 0d;

            for (int tx = tileMin.getX(); tx <= tileMax.getX(); tx++) {
                for (int tz = tileMin.getY(); tz <= tileMax.getY(); tz++) {
                    Vector2i tile = new Vector2i(tx, tz);
                    TileState oldState = map.getMapTileState().get(tx, tz).getState();
                    boolean wasHires = (oldState == TileState.RENDERED || oldState == TileState.RENDERED_EDGE);
                    boolean wasLowresOnly = (oldState == TileState.LOW_INHABITED_TIME_LOWRES);
                    boolean hadData = wasHires || wasLowresOnly;
                    boolean forced = force.test(oldState);
                    boolean completelyHidden = map.getMapSettings().isTileCompletelyHidden(tile, tileGrid);
                    boolean hiddenChanged = map.isCellHiddenDelta(tx, tz, tileGrid);
                    boolean inside = !completelyHidden && map.getMapSettings().isInsideRenderBoundaries(tile, tileGrid, true);

                    if (!inside) {
                        if (hadData || (oldState == TileState.OUT_OF_BOUNDS && hiddenChanged)) {
                            anyRegionWork = true;
                            regionWork += (!completelyHidden && wantFill) ? 0.22d : 0.01d;
                        } else if (!completelyHidden && wantFill && (forced || hiddenChanged)) {
                            anyRegionWork = true;
                            regionWork += 0.22d;
                        } else if (hiddenChanged) {
                            anyRegionWork = true;
                            regionWork += 0.01d;
                        }
                        continue;
                    }

                    boolean maskAllowsHires = (activityMask == null || activityMask.isTileActive(tx, tz, tileGrid, chunkGrid));
                    if (maskAllowsHires) {
                        anyRegionWork = true;
                        regionWork += (wasHires && !forced && !hiddenChanged) ? 0.02d : 1.0d;
                    } else if (wantFill) {
                        anyRegionWork = true;
                        if (wasHires && !forced && !hiddenChanged) {
                            regionWork += 0.01d;
                        } else if (!wasLowresOnly || forced || hiddenChanged) {
                            regionWork += 0.22d;
                        } else {
                            regionWork += 0.005d;
                        }
                    } else if (hadData || hiddenChanged) {
                        anyRegionWork = true;
                        regionWork += 0.01d;
                    }
                }
            }

            if ((rIdx & 63) == 0 || rIdx + 1 == totalRegions) {
                this.phaseDoneRegions = rIdx + 1;
                this.progress = Math.clamp((rIdx + 1) / (double) totalRegions, 0d, 1d);
            }

            if (!anyRegionWork) {
                preExcludedRegions++;
                if (regionLastUpdated > 0
                        && map.getMapSettings().isCheckForRemovedRegions()
                        && !map.getWorld().getRegion(region.getX(), region.getY()).exists()) {
                    map.getMapRegionState().delete(region.getX(), region.getY());
                }
                continue;
            }

            regionTasks.add(new WorldRegionUpdateTask(map, region, force, Math.max(0.005d, regionWork), regionLastUpdated));
        }

        if (preExcludedRegions > 0) {
            Logger.global.logInfo("Prepared map '%s': %d regions scheduled (%d inactive regions pre-excluded)"
                    .formatted(map.getId(), regionTasks.size(), preExcludedRegions));
        }

        regionTasks.sort(WorldRegionUpdateTask.regionLastUpdatedComparator(WorldRegionUpdateTask.defaultComparator(Vector2i.ZERO)));

        // save map before and after the whole update
        ArrayList<RenderTask> tasks = new ArrayList<>(regionTasks.size() + 2);
        tasks.add(new MapSaveTask(map));
        tasks.addAll(regionTasks);
        tasks.add(new MapSaveTask(map, commitHiddenMasks));

        return tasks;
    }

    private @Nullable Collection<Vector2i> findRegions() {
        World world = map.getWorld();
        Grid regionGrid = world.getRegionGrid();

        Predicate<Vector2i> regionBoundsFilter = map.getMapSettings().getCellRenderBoundariesFilter(regionGrid, true);
        Predicate<Vector2i> regionRadiusFilter;
        if (center == null || radius == null || radius < 0) {
            regionRadiusFilter = r -> true;
        } else {
            Vector2i halfCell = regionGrid.getGridSize().div(2);
            long increasedRadiusSquared = (long) Math.pow(radius + Math.ceil(halfCell.length()), 2);
            regionRadiusFilter = r -> {
                Vector2i min = regionGrid.getCellMin(r);
                Vector2i regionCenter = min.add(halfCell);
                return regionCenter.toLong().distanceSquared(center.toLong()) <= increasedRadiusSquared;
            };
        }

        Set<Vector2i> regions = new HashSet<>();
        AtomicBoolean anyRegionFound = new AtomicBoolean(false);

        // update all regions in the world-files
        world.listRegions().stream()
                .peek(_ -> anyRegionFound.set(true))
                .filter(regionBoundsFilter)
                .filter(regionRadiusFilter)
                .forEach(regions::add);

        // no regions could mean the world might be configured incorrectly so we don't update anything to avoid accidentally deleting the entire map
        if (!anyRegionFound.get()) {
            Logger.global.logWarning("No regions found in world '%s', update-task for map '%s' will not be created."
                    .formatted(map.getWorld().getId(), map.getId()));
            return null;
        }

        // also add regions that have a "lastUpdateTime" timestamp in the map-state data
        // (they might have been rendered before but deleted or hidden now)
        if (map.getMapSettings().isCheckForRemovedRegions() || map.hasHiddenDelta()) {
            boolean checkAllRemoved = map.getMapSettings().isCheckForRemovedRegions();
            try {
                map.getMapRegionState().forEach((x, z, _) -> {
                    Vector2i region = new Vector2i(x, z);
                    if (regionRadiusFilter.test(region)
                            && (checkAllRemoved || map.isCellHiddenDelta(x, z, regionGrid))) {
                        regions.add(region);
                    }
                });
            } catch (IOException ex) {
                Logger.global.logError("Failed to iterate over map region-state", ex);
            }
        }

        return regions;
    }

    public static MapUpdatePreparationTask updateMap(BmMap map, RenderManager renderManager) {
        return builder()
                .map(map)
                .taskConsumer(renderManager::scheduleRenderTask)
                .build();
    }

    public static MapUpdatePreparationTask updateMap(BmMap map, TileUpdateStrategy force, RenderManager renderManager) {
        return builder()
                .map(map)
                .force(force)
                .taskConsumer(renderManager::scheduleRenderTask)
                .build();
    }

}
