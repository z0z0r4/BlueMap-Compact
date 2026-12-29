package de.bluecolored.bluemap.core.map.lowres;

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.storage.compression.Compression;
import de.bluecolored.bluemap.core.storage.file.FileMapStorage;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.util.math.Color;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;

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

    @Test
    public void testDownsampleIgnoresVoidPixelsForHeightAndLight(@TempDir Path tempDir) throws IOException {
        FileMapStorage storage = new FileMapStorage(tempDir, Compression.NONE, false, LowresFormat.PNG);
        LowresLayer lod2 = new LowresLayer(storage.lowresTiles(2), new Grid(10), 5, 2, null);
        LowresLayer lod1 = new LowresLayer(storage.lowresTiles(1), new Grid(10), 5, 1, lod2);

        // Set a single valid pixel inside the 5x5 group (0..4, 0..4); other 24 pixels are void (alpha=0)
        lod1.set(0, 0, 1, 1, new Color().set(0xFF4F8E32), 72, 11);
        lod1.save();
        lod2.save();

        LowresTile loadedLod2;
        try (var in = storage.lowresTiles(2).read(0, 0)) {
            assertTrue(in != null, "Expected LOD 2 tile to be written");
            loadedLod2 = new LowresTile(new Vector2i(10, 10), in, LowresFormat.PNG);
        }
        // Valid-pixel height & light must NOT be diluted by 24 void pixels (72, NOT 72/25=2!)
        assertEquals(72, loadedLod2.getHeight(0, 0));
        assertEquals(11, loadedLod2.getBlockLight(0, 0));
        // Alpha must still be diluted (1 / 25 ~= 0.04)
        Color c = new Color();
        loadedLod2.getColor(0, 0, c);
        assertTrue(c.a > 0f && c.a < 0.1f, "Expected diluted alpha ~0.04, got " + c.a);
    }

}
