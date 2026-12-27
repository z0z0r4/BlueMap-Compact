package de.bluecolored.bluemap.core.map.hires;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class PRBMWriterV3Test {

    @Test
    public void testClassAAllDirsAndEscapeWithRandomOffset() throws IOException {
        ArrayTileModel m = new ArrayTileModel(20);

        // +Y top face (Class A, white tint)
        int f0 = m.add(2);
        m.setPositions(f0,     0, 64, 0,  0, 64, 1,  1, 64, 1);
        m.setPositions(f0 + 1, 0, 64, 0,  1, 64, 1,  1, 64, 0);
        m.setUvs(f0,     0, 0,  0, 1,  1, 1);
        m.setUvs(f0 + 1, 0, 0,  1, 1,  1, 0);
        m.setAOs(f0, 1f, 0.75f, 0.5f);
        m.setAOs(f0 + 1, 1f, 0.5f, 0.25f);
        m.setColor(f0, 1f, 1f, 1f);
        m.setColor(f0 + 1, 1f, 1f, 1f);
        m.setBlocklight(f0, 4); m.setBlocklight(f0 + 1, 4);
        m.setSunlight(f0, 15); m.setSunlight(f0 + 1, 15);
        m.setMaterialIndex(f0, 2); m.setMaterialIndex(f0 + 1, 2);

        // +Y tinted face (Class A, biome tint)
        int f1 = m.add(2);
        m.setPositions(f1,     1, 64, 0,  1, 64, 1,  2, 64, 1);
        m.setPositions(f1 + 1, 1, 64, 0,  2, 64, 1,  2, 64, 0);
        m.setUvs(f1,     0, 1,  1, 1,  1, 0);
        m.setUvs(f1 + 1, 0, 1,  1, 0,  0, 0);
        m.setAOs(f1, 1f, 1f, 1f);
        m.setAOs(f1 + 1, 1f, 1f, 1f);
        m.setColor(f1, 0.5f, 0.8f, 0.3f);
        m.setColor(f1 + 1, 0.5f, 0.8f, 0.3f);
        m.setBlocklight(f1, 0); m.setBlocklight(f1 + 1, 0);
        m.setSunlight(f1, 14); m.setSunlight(f1 + 1, 14);
        m.setMaterialIndex(f1, 2); m.setMaterialIndex(f1 + 1, 2);

        // Escape quad (short_grass-style angled quad with sunlight bit-4 randomOffset flag!)
        int f2 = m.add(2);
        m.setPositions(f2,     0.15f, 65f, 0.15f,  0.15f, 66f, 0.15f,  0.85f, 66f, 0.85f);
        m.setPositions(f2 + 1, 0.15f, 65f, 0.15f,  0.85f, 66f, 0.85f,  0.85f, 65f, 0.85f);
        m.setUvs(f2,     0, 0,  0, 1,  1, 1);
        m.setUvs(f2 + 1, 0, 0,  1, 1,  1, 0);
        m.setAOs(f2, 1f, 1f, 1f);
        m.setAOs(f2 + 1, 1f, 1f, 1f);
        m.setColor(f2, 0.4f, 0.7f, 0.2f);
        m.setColor(f2 + 1, 0.4f, 0.7f, 0.2f);
        m.setBlocklight(f2, 0); m.setBlocklight(f2 + 1, 0);
        m.setSunlight(f2, 15 | 0x10); m.setSunlight(f2 + 1, 15 | 0x10);
        m.setMaterialIndex(f2, 9); m.setMaterialIndex(f2 + 1, 9);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (PRBMWriter w = new PRBMWriter(baos)) {
            w.write(m);
        }

        byte[] data = baos.toByteArray();
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(3, data[0] & 0xFF); // version 3
        int totalVerts = (data[2] & 0xFF) | ((data[3] & 0xFF) << 8) | ((data[4] & 0xFF) << 16);
        int caGroupCount = bb.getInt(8);
        int caCount = bb.getInt(12);
        assertEquals(12, totalVerts); // 3 quads * 4 verts
        assertEquals(1, caGroupCount); // 1 group: (+Y, mat=2)
        assertEquals(2, caCount);      // 2 Class A quads

        // Escape stream must contain the 1 angled randomOffset quad (size << PRBM v1/v2!)
        assertTrue(data.length < 220, "Expected compact PRBM v3 payload, got " + data.length);
    }

}
