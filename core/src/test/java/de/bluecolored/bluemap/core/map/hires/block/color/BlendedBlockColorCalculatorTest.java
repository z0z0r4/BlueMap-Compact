package de.bluecolored.bluemap.core.map.hires.block.color;

import de.bluecolored.bluemap.core.util.math.Color;
import de.bluecolored.bluemap.core.world.biome.Biome;
import de.bluecolored.bluemap.core.world.BlockEntity;
import de.bluecolored.bluemap.core.world.BlockState;
import de.bluecolored.bluemap.core.world.LightData;
import de.bluecolored.bluemap.core.world.block.BlockAccess;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlendedBlockColorCalculatorTest {

    @Test
    void uniformFastPathReturnsPremultipliedColor() {
        BlockColorCalculator delegate = (block, blockState, target) ->
                target.set(0.2f, 0.4f, 0.8f, 1.0f, false);

        BlendedBlockColorCalculator calc = new BlendedBlockColorCalculator(delegate, 2, 1);

        BlockAccess uniformBlock = new BlockAccess() {
            @Override public int getX() { return 4; }
            @Override public int getY() { return 64; }
            @Override public int getZ() { return 4; }
            @Override public void set(int x, int y, int z) {}
            @Override public BlockAccess copy() { return this; }
            @Override public BlockState getBlockState() { return BlockState.AIR; }
            @Override public LightData getLightData() { return new LightData(15, 0); }
            @Override public Biome getBiome() { return Biome.DEFAULT; }
            @Override public BlockEntity getBlockEntity() { return null; }
            @Override public boolean hasOceanFloorY() { return false; }
            @Override public int getOceanFloorY() { return 0; }
            @Override public boolean isUniformBiomeNeighborhood() { return true; }
        };

        Color tint = calc.getBlockColor(uniformBlock, BlockState.AIR, new Color());
        assertTrue(tint.premultiplied, "tint color from uniform fast path must be premultiplied");
        assertEquals(1.0f, tint.a, 1e-6f);

        // Simulate ResourceModelRenderer.createElementFace with a translucent texture color
        Color mapColor = new Color().set(0.1f, 0.2f, 0.3f, 0.5f, true);
        mapColor.multiply(tint);
        Color blockColor = new Color().set(0, 0, 0, 0, true);
        assertDoesNotThrow(() -> blockColor.add(mapColor));
    }

}
