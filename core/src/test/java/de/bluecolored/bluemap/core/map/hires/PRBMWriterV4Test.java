package de.bluecolored.bluemap.core.map.hires;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class PRBMWriterV4Test {

    private static void addCrossQuad(ArrayTileModel m, int bx, int by, int bz, int mat, int sl, float r, float g, float b) {
        int f = m.add(2);
        m.setPositions(f,     bx + 0.15f, by + 0f, bz + 0.15f,  bx + 0.15f, by + 1f, bz + 0.15f,  bx + 0.85f, by + 1f, bz + 0.85f);
        m.setPositions(f + 1, bx + 0.15f, by + 0f, bz + 0.15f,  bx + 0.85f, by + 1f, bz + 0.85f,  bx + 0.85f, by + 0f, bz + 0.85f);
        m.setUvs(f,     0, 0,  0, 1,  1, 1);
        m.setUvs(f + 1, 0, 0,  1, 1,  1, 0);
        m.setAOs(f, 1f, 1f, 1f);
        m.setAOs(f + 1, 1f, 1f, 1f);
        m.setColor(f, r, g, b);
        m.setColor(f + 1, r, g, b);
        m.setBlocklight(f, 0); m.setBlocklight(f + 1, 0);
        m.setSunlight(f, sl); m.setSunlight(f + 1, sl);
        m.setMaterialIndex(f, mat); m.setMaterialIndex(f + 1, mat);
    }

    @Test
    public void testClassAAndTemplateDeduplicationIncludingNegativeY() throws IOException {
        ArrayTileModel m = new ArrayTileModel(20);

        // 1 Class A +Y unit quad
        int f0 = m.add(2);
        m.setPositions(f0,     0, 64, 0,  0, 64, 1,  1, 64, 1);
        m.setPositions(f0 + 1, 0, 64, 0,  1, 64, 1,  1, 64, 0);
        m.setUvs(f0,     0, 0,  0, 1,  1, 1);
        m.setUvs(f0 + 1, 0, 0,  1, 1,  1, 0);
        m.setAOs(f0, 1f, 0.75f, 0.5f);
        m.setAOs(f0 + 1, 1f, 0.5f, 0.25f);
        m.setColor(f0, 1f, 1f, 1f);
        m.setColor(f0 + 1, 1f, 1f, 1f);
        m.setBlocklight(f0, 0); m.setBlocklight(f0 + 1, 0);
        m.setSunlight(f0, 15); m.setSunlight(f0 + 1, 15);
        m.setMaterialIndex(f0, 2); m.setMaterialIndex(f0 + 1, 2);

        // 4 identical-shape plants at negative Y, normal Y, high Y (319) with different tints & 0x10 flag
        addCrossQuad(m, 0, -64, 0, 9, 15 | 0x10, 0.4f, 0.7f, 0.2f);
        addCrossQuad(m, 5,  65, 3, 9, 14 | 0x10, 0.5f, 0.8f, 0.3f);
        addCrossQuad(m, 12, 65, 9, 9, 15 | 0x10, 0.4f, 0.7f, 0.2f);
        addCrossQuad(m, 31, 319, 31, 9, 13 | 0x10, 0.3f, 0.6f, 0.1f);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (PRBMWriter w = new PRBMWriter(baos)) {
            w.write(m);
        }

        byte[] data = baos.toByteArray();
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(4, data[0] & 0xFF);
        int totalVerts = (data[2] & 0xFF) | ((data[3] & 0xFF) << 8) | ((data[4] & 0xFF) << 16);
        int caGroups = bb.getInt(8);
        int caCount = bb.getInt(12);
        assertEquals(20, totalVerts); // 5 quads * 4 verts
        assertEquals(1, caGroups);
        assertEquals(1, caCount);

        // Skip palette, caGroups, coords, ao, light, flags, tint -> read tmplCount, instCount
        int p = 16;
        int palCount = bb.getShort(p) & 0xFFFF; p += 2 + (palCount - 1) * 3;
        p += caGroups * 9;
        int coordsLen = bb.getInt(p); p += 4 + coordsLen + caCount * 3;
        int tintLen = bb.getInt(p); p += 4 + tintLen;
        int tmplCount = bb.getInt(p);
        int instCount = bb.getInt(p + 4);
        assertEquals(1, tmplCount); // All 4 plants collapse into 1 canonical lossless template!
        assertEquals(4, instCount);
    }

}
