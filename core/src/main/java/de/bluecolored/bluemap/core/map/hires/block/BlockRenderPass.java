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
package de.bluecolored.bluemap.core.map.hires.block;

import com.flowpowered.math.vector.Vector3i;
import de.bluecolored.bluemap.core.map.TextureGallery;
import de.bluecolored.bluemap.core.map.TileMetaConsumer;
import de.bluecolored.bluemap.core.map.hires.RenderPass;
import de.bluecolored.bluemap.core.map.hires.RenderSettings;
import de.bluecolored.bluemap.core.map.hires.TileModelView;
import de.bluecolored.bluemap.core.map.mask.Mask;
import de.bluecolored.bluemap.core.resources.pack.resourcepack.ResourcePack;
import de.bluecolored.bluemap.core.util.Tristate;
import de.bluecolored.bluemap.core.util.math.Color;
import de.bluecolored.bluemap.core.world.BlockState;
import de.bluecolored.bluemap.core.world.Chunk;
import de.bluecolored.bluemap.core.world.World;
import de.bluecolored.bluemap.core.world.block.Block;
import de.bluecolored.bluemap.core.world.block.BlockNeighborhood;

public class BlockRenderPass implements RenderPass {

    private final ResourcePack resourcePack;
    private final RenderSettings renderSettings;
    private final BlockStateModelRenderer blockRenderer;
    private World cachedWorld;
    private BlockNeighborhood cachedBlock;

    public BlockRenderPass(ResourcePack resourcePack, TextureGallery textureGallery, RenderSettings renderSettings) {
        this.resourcePack = resourcePack;
        this.renderSettings = renderSettings;
        this.blockRenderer = new BlockStateModelRenderer(resourcePack, textureGallery, renderSettings);
    }

    @Override
    public void render(World world, Vector3i modelMin, Vector3i modelMax, Vector3i modelAnchor, TileModelView model, TileMetaConsumer tileMetaConsumer) {
        int maxHeight, minY, maxY;
        double topBlockLight;
        Color columnColor = new Color(), blockColor = new Color();
        if (cachedBlock == null || cachedWorld != world) {
            cachedWorld = world;
            cachedBlock = new BlockNeighborhood(new Block(world, 0, 0, 0), resourcePack, renderSettings, world.getDimensionType());
        }
        BlockNeighborhood block = cachedBlock;
        Mask effectiveMask = renderSettings.getRenderMask();
        boolean topOnly = renderSettings.isRenderTopOnly();
        boolean skyLightCaveMode = !renderSettings.isCaveDetectionUsesBlockLight();
        int removeCavesBelowY = renderSettings.getRemoveCavesBelowY();
        int caveOceanFloorOffset = renderSettings.getCaveDetectionOceanFloor();
        int anchorX = modelAnchor.getX(), anchorY = modelAnchor.getY(), anchorZ = modelAnchor.getZ();

        int minX = modelMin.getX(), maxX = modelMax.getX();
        int minZ = modelMin.getZ(), maxZ = modelMax.getZ();
        int modelMinY = modelMin.getY(), modelMaxY = modelMax.getY();
        int minChunkX = minX >> 4, maxChunkX = maxX >> 4;
        int minChunkZ = minZ >> 4, maxChunkZ = maxZ >> 4;

        int x, y, z;
        try {
        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            int cBlockMinX = chunkX << 4;
            int cxMin = Math.max(minX, cBlockMinX);
            int cxMax = Math.min(maxX, cBlockMinX + 15);
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                int cBlockMinZ = chunkZ << 4;
                int czMin = Math.max(minZ, cBlockMinZ);
                int czMax = Math.min(maxZ, cBlockMinZ + 15);
                Tristate chunkBounds = effectiveMask.test(
                        cBlockMinX, Integer.MIN_VALUE, cBlockMinZ,
                        cBlockMinX + 15, Integer.MAX_VALUE, cBlockMinZ + 15
                );
                if (chunkBounds == Tristate.FALSE) {
                    columnColor.set(0, 0, 0, 0, true);
                    for (x = cxMin; x <= cxMax; x++) {
                        for (z = czMin; z <= czMax; z++) {
                            tileMetaConsumer.set(x, z, columnColor, 0, 0);
                        }
                    }
                    continue;
                }
                boolean chunkAllInside = (chunkBounds == Tristate.TRUE);
                Chunk chunk = world.getChunk(chunkX, chunkZ);
                boolean hasOceanFloor = chunk.hasOceanFloorHeights();

                for (x = cxMin; x <= cxMax; x++) {
                    int lx = x & 15;
                    boolean xInterior = lx >= 1 && lx <= 14;
                    for (z = czMin; z <= czMax; z++) {

                        maxHeight = Integer.MIN_VALUE;
                        topBlockLight = 0;

                        columnColor.set(0, 0, 0, 0, true);

                        boolean colInside;
                        boolean colAllInside;
                        if (chunkAllInside) {
                            colInside = true;
                            colAllInside = true;
                        } else {
                            Tristate colBounds = effectiveMask.test(x, Integer.MIN_VALUE, z, x, Integer.MAX_VALUE, z);
                            colInside = colBounds.getOr(true);
                            colAllInside = (colBounds == Tristate.TRUE);
                        }

                        if (colInside) {
                            minY = Math.max(modelMinY, chunk.getMinY(x, z));
                            maxY = Math.min(modelMaxY, chunk.getMaxY(x, z));

                            int lz = z & 15;
                            boolean canFastCullDarkInterior = chunkAllInside && skyLightCaveMode && xInterior && (lz >= 1 && lz <= 14);
                            int caveMaxY = canFastCullDarkInterior
                                    ? (hasOceanFloor ? Math.min(removeCavesBelowY, chunk.getOceanFloorY(x, z) + caveOceanFloorOffset) : removeCavesBelowY)
                                    : Integer.MIN_VALUE;

                            for (y = maxY; y >= minY; y--) {
                                if (chunk.isSectionEmpty(y >> 4)) {
                                    y = (y & ~15);
                                    continue;
                                }
                                if (!colAllInside && !effectiveMask.test(x, y, z)) continue;

                                BlockState bs = chunk.getBlockState(x, y, z);
                                if (bs.isAir()) {
                                    if (columnColor.a < 1.0f) {
                                        int bl = chunk.getBlockLightLevel(x, y, z);
                                        if (bl > 0) topBlockLight = Math.max(topBlockLight, bl * (1 - columnColor.a));
                                    }
                                    continue;
                                }

                                if (y < caveMaxY && chunk.isZeroSkyLightInterior14(x, y, z)) {
                                    if (columnColor.a < 1.0f) {
                                        int bl = chunk.getBlockLightLevel(x, y, z);
                                        if (bl > 0) topBlockLight = Math.max(topBlockLight, bl * (1 - columnColor.a));
                                    }
                                    continue;
                                }

                                block.set(x, y, z);

                                model.initialize();

                                blockRenderer.render(block, model, blockColor);

                                //update topBlockLight
                                if (columnColor.a < 1.0f) {
                                    topBlockLight = Math.max(topBlockLight, block.getBlockLightLevel() * (1 - columnColor.a));
                                }

                                // move block-model to correct position
                                if (model.getSize() > 0) {
                                    model.translate(x - anchorX, y - anchorY, z - anchorZ);
                                }

                                //update color and height (only if not 100% translucent)
                                if (blockColor.a > 0) {
                                    if (maxHeight < y) maxHeight = y;
                                    columnColor.underlay(blockColor.premultiplied());
                                }

                                if (topOnly && blockColor.a > 0.999 && block.getProperties().isCulling())
                                    break;
                            }
                        }

                        if (maxHeight == Integer.MIN_VALUE)
                            maxHeight = 0;

                        tileMetaConsumer.set(x, z, columnColor, maxHeight, (int) topBlockLight);
                    }
                }
            }
        }
        } finally {
            block.releaseChunkRefs();
        }
    }
}
