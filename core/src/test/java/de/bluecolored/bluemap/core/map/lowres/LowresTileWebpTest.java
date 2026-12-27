package de.bluecolored.bluemap.core.map.lowres;

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.util.math.Color;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class LowresTileWebpTest {

    @Test
    public void testLosslessWebpRoundTripExactHeightAndLight() throws IOException {
        Vector2i tileSize = new Vector2i(32, 32);
        LowresTile original = new LowresTile(tileSize);

        for (int x = 0; x <= tileSize.getX(); x++) {
            for (int z = 0; z <= tileSize.getY(); z++) {
                int height = -64 + ((x * 13 + z * 7) % 385); // -64 .. 320
                int blockLight = (x + z) & 0x0f;            // 0 .. 15
                Color c = new Color();
                c.set(0xFF000000 | (((x * 7) & 0xff) << 16) | (((z * 7) & 0xff) << 8) | (((x + z) * 5) & 0xff));
                original.set(x, z, c, height, blockLight);
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        original.save(out, "webp");

        LowresTile decoded = new LowresTile(tileSize, new ByteArrayInputStream(out.toByteArray()));

        Color origColor = new Color();
        Color decColor = new Color();
        for (int x = 0; x <= tileSize.getX(); x++) {
            for (int z = 0; z <= tileSize.getY(); z++) {
                int expectedHeight = original.getHeight(x, z);
                int actualHeight = decoded.getHeight(x, z);
                assertEquals(expectedHeight, actualHeight, "Height mismatch at " + x + "," + z);

                int expectedLight = original.getBlockLight(x, z);
                int actualLight = decoded.getBlockLight(x, z);
                assertEquals(expectedLight, actualLight, "BlockLight mismatch at " + x + "," + z);

                original.getColor(x, z, origColor);
                decoded.getColor(x, z, decColor);
                assertEquals(origColor.getInt(), decColor.getInt(), "Color mismatch at " + x + "," + z);
            }
        }
    }

}
