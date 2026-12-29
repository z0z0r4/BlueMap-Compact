package de.bluecolored.bluemap.core.map.lowres;

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.util.math.Color;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class LowresTileTest {

    @Test
    public void testBlankTileIsEmptyAndMetaOpaqueZero() {
        LowresTile tile = new LowresTile(new Vector2i(8, 8));
        assertTrue(tile.isEmpty());
        assertFalse(tile.isModified());
        assertEquals(0, tile.getHeight(0, 0));
        assertEquals(0, tile.getBlockLight(0, 0));
        assertEquals(0, tile.getHeight(8, 8));
        assertEquals(0, tile.getBlockLight(8, 8));
    }

    @Test
    public void testPartialTilePngRoundTripPreservesValidAndVoidPixels() throws IOException {
        Vector2i size = new Vector2i(8, 8);
        LowresTile tile = new LowresTile(size);
        Color grass = new Color().set(0xFF4F8E32);
        tile.set(2, 3, grass, 72, 11);
        assertFalse(tile.isEmpty());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        tile.save(out, LowresFormat.PNG);
        assertFalse(tile.isModified());

        LowresTile loaded = new LowresTile(size, new ByteArrayInputStream(out.toByteArray()), LowresFormat.PNG);
        assertFalse(loaded.isModified());
        assertFalse(loaded.isEmpty());
        assertEquals(72, loaded.getHeight(2, 3));
        assertEquals(11, loaded.getBlockLight(2, 3));
        assertEquals(0, loaded.getHeight(0, 0));
        assertEquals(0, loaded.getBlockLight(0, 0));
        assertEquals(0, loaded.getHeight(8, 8));
        assertEquals(0, loaded.getBlockLight(8, 8));
    }

    @Test
    public void testLoadSanitizesCorruptedAlphaZeroMetaPixels() throws IOException {
        Vector2i size = new Vector2i(8, 8);
        int w = size.getX() + 1;
        int h = size.getY() + 1;
        BufferedImage img = new BufferedImage(w, h * 2, BufferedImage.TYPE_INT_ARGB);

        // One valid pixel at (3, 4) with height=65, blockLight=9
        img.setRGB(3, 4, 0xFF3377AA);
        img.setRGB(3, h + 4, 0xFF000000 | (9 << 16) | 65);

        // Simulate libwebp exact=0 corruption on void pixel (0, 0): alpha=0, bogus RGB -> +30780 height
        img.setRGB(0, 0, 0x004F8E32);
        img.setRGB(0, h, 0x0005783C);

        // Simulate corrupted meta alpha=0 even if color pixel had alpha=255
        img.setRGB(5, 5, 0xFF3377AA);
        img.setRGB(5, h + 5, 0x00037000);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);

        LowresTile loaded = new LowresTile(size, new ByteArrayInputStream(out.toByteArray()), LowresFormat.PNG);
        assertFalse(loaded.isModified());
        assertEquals(65, loaded.getHeight(3, 4));
        assertEquals(9, loaded.getBlockLight(3, 4));
        // Both corrupted pixels must be reset to height=0, blockLight=0
        assertEquals(0, loaded.getHeight(0, 0));
        assertEquals(0, loaded.getBlockLight(0, 0));
        assertEquals(0, loaded.getHeight(5, 5));
        assertEquals(0, loaded.getBlockLight(5, 5));
    }

}
