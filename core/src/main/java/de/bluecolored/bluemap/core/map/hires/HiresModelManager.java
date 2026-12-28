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
package de.bluecolored.bluemap.core.map.hires;

import com.flowpowered.math.vector.Vector2i;
import com.flowpowered.math.vector.Vector3i;
import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.map.TextureGallery;
import de.bluecolored.bluemap.core.map.TileMetaConsumer;
import de.bluecolored.bluemap.core.resources.pack.resourcepack.ResourcePack;
import de.bluecolored.bluemap.core.storage.GridStorage;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.util.math.Color;
import de.bluecolored.bluemap.core.world.World;
import de.bluecolored.bluemap.core.world.block.Block;
import de.bluecolored.bluemap.core.world.block.BlockNeighborhood;
import lombok.Getter;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

public class HiresModelManager {

    private final World world;
    private final GridStorage storage;
    private final ResourcePack resourcePack;
    private final RenderSettings renderSettings;
    @Getter
    private final HiresFormat format;
    private final ThreadLocal<Collection<RenderPass>> renderPasses;
    private final ThreadLocal<Collection<RenderPass>> topOnlyRenderPasses;
    private final ThreadLocal<HaloCollector> haloCollectors;
    private final List<Consumer<Vector2i>> tileUpdateListeners = new CopyOnWriteArrayList<>();

    @Getter
    private final Grid tileGrid;

    public HiresModelManager(World world, GridStorage storage, ResourcePack resourcePack, TextureGallery textureGallery, RenderSettings renderSettings, Grid tileGrid) {
        this(world, storage, resourcePack, textureGallery, renderSettings, tileGrid, HiresFormat.PRBM);
    }

    public HiresModelManager(World world, GridStorage storage, ResourcePack resourcePack, TextureGallery textureGallery, RenderSettings renderSettings, Grid tileGrid, HiresFormat format) {
        this.world = world;
        this.storage = storage;
        this.resourcePack = resourcePack;
        this.format = format != null ? format : HiresFormat.PRBM;
        this.renderSettings = new HiresRenderSettings(renderSettings, this.format.usesCompactClientPipeline());
        this.tileGrid = tileGrid;

        Collection<RenderPassType> renderPassTypes = List.copyOf(RenderPassType.REGISTRY.values());
        this.renderPasses = ThreadLocal.withInitial(() -> renderPassTypes.stream()
                .map(type -> type.create(resourcePack, textureGallery, this.renderSettings))
                .toList()
        );
        RenderSettings topOnlySettings = new TopOnlyRenderSettings(this.renderSettings);
        this.topOnlyRenderPasses = ThreadLocal.withInitial(() -> renderPassTypes.stream()
                .map(type -> type.create(resourcePack, textureGallery, topOnlySettings))
                .toList()
        );
        this.haloCollectors = ThreadLocal.withInitial(() -> new HaloCollector(world, resourcePack, this.renderSettings));
    }

    /**
     * Renders the given world tile with the provided render-settings
     */
    public void render(Vector2i tile, TileMetaConsumer tileMetaConsumer, boolean save) {
        Vector3i modelMin = new Vector3i(tileGrid.getCellMinX(tile.getX()), Integer.MIN_VALUE, tileGrid.getCellMinY(tile.getY()));
        Vector3i modelMax = new Vector3i(tileGrid.getCellMaxX(tile.getX()), Integer.MAX_VALUE, tileGrid.getCellMaxY(tile.getY()));
        Vector3i modelAnchor = new Vector3i(modelMin.getX(), 0, modelMin.getZ());

        if (save) {
            ArrayTileModel model = ArrayTileModel.instancePool().claimInstance();
            TileModelView modelView = new TileModelView(model);

            try {
                for (RenderPass renderPass : renderPasses.get()) {
                    renderPass.render(world, modelMin, modelMax, modelAnchor, modelView.initialize(), tileMetaConsumer);
                }
            } catch (MaxCapacityReachedException ex) {
                Logger.global.noFloodWarning("max-capacity-reached",
                        "One or more map-tiles are too complex to be completed (@~ %s to %s): %s".formatted(modelMin, modelMax, ex));
            }

            if (format.usesCompactClientPipeline()) {
                int tileW = modelMax.getX() - modelMin.getX() + 1;
                int tileH = modelMax.getZ() - modelMin.getZ() + 1;
                HaloCollector hc = haloCollectors.get();
                hc.collect(model, modelAnchor.getX(), modelAnchor.getZ(), tileW, tileH);
                save(model, tile, modelAnchor.getX(), modelAnchor.getZ(), hc.haloLx, hc.haloLy, hc.haloLz, hc.haloCount);
            } else {
                save(model, tile, modelAnchor.getX(), modelAnchor.getZ(), null, null, null, 0);
            }

            ArrayTileModel.instancePool().recycleInstance(model);
        } else {
            TileModelView modelView = new TileModelView(VoidTileModel.INSTANCE);
            for (RenderPass renderPass : topOnlyRenderPasses.get()) {
                renderPass.render(world, modelMin, modelMax, modelAnchor, modelView.initialize(), tileMetaConsumer);
            }
        }

    }

    /**
     * Un-renders a tile.
     * The hires tile is deleted and the tileMetaConsumer (lowres) is updated with default values in the tiles area.
     */
    public void deleteHiresTile(Vector2i tile) {
        try {
            storage.delete(tile.getX(), tile.getY());
        } catch (IOException ex) {
            Logger.global.logError("Failed to delete hires model: " + tile, ex);
        }
    }

    public void unrender(Vector2i tile, TileMetaConsumer tileMetaConsumer) {
        try {
            storage.delete(tile.getX(), tile.getY());
        } catch (IOException ex) {
            Logger.global.logError("Failed to delete hires model: " + tile, ex);
        }

        Color color = new Color();
        tileGrid.forEachIntersecting(tile, Grid.UNIT, (x, z) ->
                tileMetaConsumer.set(x, z, color, 0, 0)
        );
    }

    public void addTileUpdateListener(Consumer<Vector2i> listener) {
        tileUpdateListeners.add(listener);
    }

    public void removeTileUpdateListener(Consumer<Vector2i> listener) {
        tileUpdateListeners.remove(listener);
    }

    private void save(final ArrayTileModel model, Vector2i tile, int anchorX, int anchorZ,
                      int[] haloLx, int[] haloLy, int[] haloLz, int haloCount) {
        try {
            storage.write(tile.getX(), tile.getY(), (OutputStream out) ->
                    format.write(model, anchorX, anchorZ, haloLx, haloLy, haloLz, haloCount, out));
        } catch (IOException e){
            Logger.global.logError("Failed to save hires model: " + tile, e);
            return;
        }

        // notify listeners that the tile changed
        for (Consumer<Vector2i> listener : this.tileUpdateListeners) {
            listener.accept(tile);
        }
    }

    /**
     * Reusable per-thread zero-allocation collector for 1-block outer border halo occluders
     * so BMT client-side AO matches seamlessly across tile seams.
     */
    private static final class HaloCollector {
        private final BlockNeighborhood block;
        private long[] seenKeys = new long[4096];
        private boolean[] seenUsed = new boolean[4096];
        private int seenCount;
        int[] haloLx = new int[2048];
        int[] haloLy = new int[2048];
        int[] haloLz = new int[2048];
        int haloCount;

        HaloCollector(World world, ResourcePack resourcePack, RenderSettings renderSettings) {
            this.block = new BlockNeighborhood(new Block(world, 0, 0, 0), resourcePack, renderSettings, world.getDimensionType());
        }

        void collect(ArrayTileModel model, int anchorX, int anchorZ, int tileW, int tileH) {
            haloCount = 0;
            if (seenCount > 0) {
                Arrays.fill(seenUsed, false);
                seenCount = 0;
            }

            float[] pos = model.position;
            int totalVerts = model.size * 3;
            float maxXEdge = tileW - 0.001f;
            float maxZEdge = tileH - 0.001f;

            for (int v = 0; v < totalVerts; v++) {
                int p = v * 3;
                float x = pos[p];
                float z = pos[p + 2];
                boolean onMinX = x <= 0.001f;
                boolean onMaxX = x >= maxXEdge;
                boolean onMinZ = z <= 0.001f;
                boolean onMaxZ = z >= maxZEdge;
                if (!(onMinX || onMaxX || onMinZ || onMaxZ)) continue;

                int by = (int) Math.floor(pos[p + 1]);
                int bx = (int) Math.floor(x);
                int bz = (int) Math.floor(z);
                if (bx < 0) bx = 0; else if (bx >= tileW) bx = tileW - 1;
                if (bz < 0) bz = 0; else if (bz >= tileH) bz = tileH - 1;

                if (onMinX) probeCol(-1, by, bz, anchorX, anchorZ);
                if (onMaxX) probeCol(tileW, by, bz, anchorX, anchorZ);
                if (onMinZ) probeCol(bx, by, -1, anchorX, anchorZ);
                if (onMaxZ) probeCol(bx, by, tileH, anchorX, anchorZ);
                if (onMinX && onMinZ) probeCol(-1, by, -1, anchorX, anchorZ);
                if (onMinX && onMaxZ) probeCol(-1, by, tileH, anchorX, anchorZ);
                if (onMaxX && onMinZ) probeCol(tileW, by, -1, anchorX, anchorZ);
                if (onMaxX && onMaxZ) probeCol(tileW, by, tileH, anchorX, anchorZ);
            }
        }

        private void probeCol(int lx, int by, int lz, int anchorX, int anchorZ) {
            probe(lx, by - 1, lz, anchorX, anchorZ);
            probe(lx, by, lz, anchorX, anchorZ);
            probe(lx, by + 1, lz, anchorX, anchorZ);
        }

        private void probe(int lx, int ly, int lz, int anchorX, int anchorZ) {
            long key = ((long) (lx & 0x1FFFFF))
                    | (((long) (lz & 0x1FFFFF)) << 21)
                    | (((long) (ly & 0x3FFFFF)) << 42);
            if (!markSeen(key)) return;

            block.set(anchorX + lx, ly, anchorZ + lz);
            if (!block.isRemoveIfCave() && block.getProperties().isOccluding()) {
                if (haloCount == haloLx.length) {
                    int nc = haloLx.length * 2;
                    haloLx = Arrays.copyOf(haloLx, nc);
                    haloLy = Arrays.copyOf(haloLy, nc);
                    haloLz = Arrays.copyOf(haloLz, nc);
                }
                haloLx[haloCount] = lx;
                haloLy[haloCount] = ly;
                haloLz[haloCount] = lz;
                haloCount++;
            }
        }

        private boolean markSeen(long key) {
            if (seenCount * 2 >= seenKeys.length) {
                int newCap = seenKeys.length * 2;
                long[] nk = new long[newCap];
                boolean[] nu = new boolean[newCap];
                int mask = newCap - 1;
                for (int i = 0; i < seenKeys.length; i++) {
                    if (!seenUsed[i]) continue;
                    int s = mixLong(seenKeys[i]) & mask;
                    while (nu[s]) s = (s + 1) & mask;
                    nk[s] = seenKeys[i];
                    nu[s] = true;
                }
                seenKeys = nk;
                seenUsed = nu;
            }
            int mask = seenKeys.length - 1;
            int s = mixLong(key) & mask;
            while (seenUsed[s]) {
                if (seenKeys[s] == key) return false;
                s = (s + 1) & mask;
            }
            seenKeys[s] = key;
            seenUsed[s] = true;
            seenCount++;
            return true;
        }

        private static int mixLong(long x) {
            x ^= (x >>> 33);
            x *= 0xff51afd7ed558ccdL;
            x ^= (x >>> 33);
            x *= 0xc4ceb9fe1a85ec53L;
            x ^= (x >>> 33);
            return (int) x;
        }
    }

}
