package de.bluecolored.bluemap.core.map.hires;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class PRBMWriterV2Test {

    private static final class ParsedV2 {
        int version;
        int vertCount;
        int indexCount;
        float[] pos;
        float[] uv;
        byte[] normal;
        byte[] color;
        byte[] ao;
        byte[] blocklight;
        byte[] sunlight;
        List<int[]> groups = new ArrayList<>();
    }

    private static ParsedV2 parseV2(byte[] data) {
        ParsedV2 out = new ParsedV2();
        out.version = data[0] & 0xFF;
        int attrCount = data[1] & 0x1F;
        out.vertCount = (data[2] & 0xFF) | ((data[3] & 0xFF) << 8) | ((data[4] & 0xFF) << 16);
        out.indexCount = (data[5] & 0xFF) | ((data[6] & 0xFF) << 8) | ((data[7] & 0xFF) << 16);

        int p = 8;
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        for (int a = 0; a < attrCount; a++) {
            int end = p;
            while (data[end] != 0) end++;
            String name = new String(data, p, end - p);
            int af = data[end + 1] & 0xFF;
            int card = ((af >> 4) & 3) + 1;
            int enc = af & 0x0F;
            int bpe = switch (enc) {
                case 1, 6, 10 -> 4;
                case 4, 8 -> 2;
                default -> 1;
            };
            p = ((end + 2) + 3) & ~3;
            int len = card * out.vertCount;
            switch (name) {
                case "position" -> {
                    out.pos = new float[len];
                    for (int i = 0; i < len; i++) out.pos[i] = bb.getFloat(p + i * 4);
                }
                case "uv" -> {
                    out.uv = new float[len];
                    for (int i = 0; i < len; i++) out.uv[i] = bb.getFloat(p + i * 4);
                }
                case "normal" -> {
                    out.normal = new byte[len];
                    System.arraycopy(data, p, out.normal, 0, len);
                }
                case "color" -> {
                    out.color = new byte[len];
                    System.arraycopy(data, p, out.color, 0, len);
                }
                case "ao" -> {
                    out.ao = new byte[len];
                    System.arraycopy(data, p, out.ao, 0, len);
                }
                case "blocklight" -> {
                    out.blocklight = new byte[len];
                    System.arraycopy(data, p, out.blocklight, 0, len);
                }
                case "sunlight" -> {
                    out.sunlight = new byte[len];
                    System.arraycopy(data, p, out.sunlight, 0, len);
                }
            }
            p += len * bpe;
        }
        p = (p + 3) & ~3;
        while (p < data.length) {
            int m = bb.getInt(p);
            if (m == -1) break;
            out.groups.add(new int[] { m, bb.getInt(p + 4), bb.getInt(p + 8) });
            p += 12;
        }
        return out;
    }

    @Test
    public void testStandardInvertedAndSoloTriangles() throws IOException {
        ArrayTileModel m = new ArrayTileModel(10);

        // Quad 0: standard (c0,c1,c2) + (c0,c2,c3) material 5
        int f0 = m.add(2);
        m.setPositions(f0,     0, 0, 0,  0, 0, 1,  1, 0, 1);
        m.setPositions(f0 + 1, 0, 0, 0,  1, 0, 1,  1, 0, 0);
        m.setUvs(f0,     0, 0,  0, 1,  1, 1);
        m.setUvs(f0 + 1, 0, 0,  1, 1,  1, 0);
        m.setAOs(f0, 1f, 0.75f, 0.5f);
        m.setAOs(f0 + 1, 1f, 0.5f, 0.25f);
        m.setColor(f0, 1f, 0.5f, 0.25f);
        m.setColor(f0 + 1, 1f, 0.5f, 0.25f);
        m.setBlocklight(f0, 7); m.setBlocklight(f0 + 1, 7);
        m.setSunlight(f0, 15 | 0x10); m.setSunlight(f0 + 1, 15 | 0x10);
        m.setMaterialIndex(f0, 5); m.setMaterialIndex(f0 + 1, 5);

        // Quad 1: invertOrientation (c2,c1,c0) + (c3,c2,c0) material 5
        int f1 = m.add(2);
        m.setPositions(f1,     1, 1, 1,  0, 1, 1,  0, 1, 0);
        m.setPositions(f1 + 1, 1, 1, 0,  1, 1, 1,  0, 1, 0);
        m.setUvs(f1,     1, 1,  0, 1,  0, 0);
        m.setUvs(f1 + 1, 1, 0,  1, 1,  0, 0);
        m.setAOs(f1, 1f, 1f, 1f);
        m.setAOs(f1 + 1, 1f, 1f, 1f);
        m.setColor(f1, 0.5f, 0.5f, 0.5f);
        m.setColor(f1 + 1, 0.5f, 0.5f, 0.5f);
        m.setBlocklight(f1, 0); m.setBlocklight(f1 + 1, 0);
        m.setSunlight(f1, 12); m.setSunlight(f1 + 1, 12);
        m.setMaterialIndex(f1, 5); m.setMaterialIndex(f1 + 1, 5);

        // Solo triangle: material 9 (becomes 1 degenerate quad)
        int f2 = m.add(1);
        m.setPositions(f2, 2, 0, 0,  3, 0, 0,  2, 1, 0);
        m.setUvs(f2, 0, 0, 1, 0, 0, 1);
        m.setAOs(f2, 1f, 1f, 1f);
        m.setColor(f2, 1f, 1f, 1f);
        m.setBlocklight(f2, 3);
        m.setSunlight(f2, 9);
        m.setMaterialIndex(f2, 9);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (PRBMWriter w = new PRBMWriter(baos)) {
            w.write(m);
        }

        ParsedV2 parsed = parseV2(baos.toByteArray());
        assertEquals(2, parsed.version);
        assertEquals(12, parsed.vertCount); // 3 quads * 4 verts (vs 5 tris * 3 = 15 verts!)
        assertEquals(0, parsed.indexCount); // implicit on client

        // Material groups in index units: mat 5 -> (0, 12), mat 9 -> (12, 6)
        assertEquals(2, parsed.groups.size());
        assertEquals(5, parsed.groups.get(0)[0]);
        assertEquals(0, parsed.groups.get(0)[1]);
        assertEquals(12, parsed.groups.get(0)[2]);
        assertEquals(9, parsed.groups.get(1)[0]);
        assertEquals(12, parsed.groups.get(1)[1]);
        assertEquals(6, parsed.groups.get(1)[2]);

        // Sunlight bit-4 flag preserved across all 4 vertices of Quad 0
        for (int v = 0; v < 4; v++) {
            assertEquals((byte) (15 | 0x10), parsed.sunlight[v]);
        }

        // Solo quad (vertices 8..11) has degenerate duplicate v3 == v2
        assertEquals(parsed.pos[10 * 3],     parsed.pos[11 * 3]);
        assertEquals(parsed.pos[10 * 3 + 1], parsed.pos[11 * 3 + 1]);
        assertEquals(parsed.pos[10 * 3 + 2], parsed.pos[11 * 3 + 2]);
    }

}
