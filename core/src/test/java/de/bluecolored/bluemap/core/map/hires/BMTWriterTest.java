package de.bluecolored.bluemap.core.map.hires;

import de.bluecolored.bluemap.core.resources.ResourcePath;
import de.bluecolored.bluemap.core.resources.pack.resourcepack.blockstate.Variant;
import de.bluecolored.bluemap.core.resources.pack.resourcepack.blockstate.VariantSet;
import de.bluecolored.bluemap.core.resources.pack.resourcepack.model.Model;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class BMTWriterTest {

    private static void addUnitFace(ArrayTileModel m, int dir, int bx, int by, int bz, int mat,
                                    int sl, int bl, boolean occ, float ao0, float ao1, float ao2, float ao3) {
        float[][] c = switch (dir) {
            case 0 -> new float[][]{{bx + 1, by, bz}, {bx + 1, by + 1, bz}, {bx + 1, by + 1, bz + 1}, {bx + 1, by, bz + 1}};
            case 1 -> new float[][]{{bx, by, bz}, {bx, by, bz + 1}, {bx, by + 1, bz + 1}, {bx, by + 1, bz}};
            case 2 -> new float[][]{{bx, by + 1, bz}, {bx, by + 1, bz + 1}, {bx + 1, by + 1, bz + 1}, {bx + 1, by + 1, bz}};
            case 3 -> new float[][]{{bx, by, bz}, {bx + 1, by, bz}, {bx + 1, by, bz + 1}, {bx, by, bz + 1}};
            case 4 -> new float[][]{{bx, by, bz + 1}, {bx + 1, by, bz + 1}, {bx + 1, by + 1, bz + 1}, {bx, by + 1, bz + 1}};
            default -> new float[][]{{bx, by, bz}, {bx, by + 1, bz}, {bx + 1, by + 1, bz}, {bx + 1, by, bz}};
        };
        int f = m.add(2);
        m.setPositions(f,     c[0][0], c[0][1], c[0][2], c[1][0], c[1][1], c[1][2], c[2][0], c[2][1], c[2][2]);
        m.setPositions(f + 1, c[0][0], c[0][1], c[0][2], c[2][0], c[2][1], c[2][2], c[3][0], c[3][1], c[3][2]);
        m.setUvs(f,     0, 0,  0, 1,  1, 1);
        m.setUvs(f + 1, 0, 0,  1, 1,  1, 0);
        m.setAOs(f, ao0, ao1, ao2);
        m.setAOs(f + 1, ao0, ao2, ao3);
        m.setColor(f, 1f, 1f, 1f);
        m.setColor(f + 1, 1f, 1f, 1f);
        m.setBlocklight(f, bl); m.setBlocklight(f + 1, bl);
        m.setSunlight(f, sl); m.setSunlight(f + 1, sl);
        m.setMaterialIndex(f, mat); m.setMaterialIndex(f + 1, mat);
        m.setOccluder(f, occ); m.setOccluder(f + 1, occ);
    }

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
        m.setOccluder(f, false); m.setOccluder(f + 1, false);
    }

    @Test
    public void testBmtMagicHaloAndUpstreamPrbm() throws IOException {
        ArrayTileModel m = new ArrayTileModel(32);
        // Border +Y faces at lx=0 and lx=127 (y=64, lz=4)
        addUnitFace(m, 2, 0, 64, 4, 2, 15, 0, true, 1f, 1f, 1f, 1f);
        addUnitFace(m, 2, 127, 64, 4, 2, 15, 0, true, 1f, 1f, 1f, 1f);
        // All 6 axis directions at interior (4,64,4)
        for (int dir = 0; dir < 6; dir++) {
            addUnitFace(m, dir, 4, 64, 4, 2, 15, 0, true, 1f, 0.75f, 0.5f, 0.25f);
        }
        // Adjacent occluder at (5,65,4)
        addUnitFace(m, 2, 5, 65, 4, 2, 15, 0, true, 1f, 1f, 1f, 1f);
        // Non-occluding glass
        addUnitFace(m, 2, 8, 64, 4, 5, 14, 3, false, 1f, 1f, 1f, 1f);
        // 4 plants with 0x10 randomOffset flag
        addCrossQuad(m, 0, -64, 0, 9, 15 | 0x10, 0.4f, 0.7f, 0.2f);
        addCrossQuad(m, 5, 65, 3, 9, 14 | 0x10, 0.5f, 0.8f, 0.3f);
        addCrossQuad(m, 12, 65, 9, 9, 15 | 0x10, 0.4f, 0.7f, 0.2f);
        addCrossQuad(m, 31, 319, 31, 9, 13 | 0x10, 0.3f, 0.6f, 0.1f);

        // 1-block outer border halo occluders just outside lx=0 (lx=-1, ly=65, lz=4)
        // and just outside lx=127 (lx=128, ly=65, lz=4)
        int[] haloLx = {-1, 128, -1};
        int[] haloLy = {65, 65, 65};
        int[] haloLz = {4, 4, 5};

        ByteArrayOutputStream bmtNoHaloOut = new ByteArrayOutputStream();
        try (BMTWriter w = new BMTWriter(bmtNoHaloOut, true)) {
            w.write(m, 0, 0, null, null, null, 0);
        }
        ByteArrayOutputStream bmtHaloOut = new ByteArrayOutputStream();
        try (BMTWriter w = new BMTWriter(bmtHaloOut, true)) {
            w.write(m, 0, 0, haloLx, haloLy, haloLz, haloLx.length);
        }
        ByteArrayOutputStream prbmOut = new ByteArrayOutputStream();
        HiresFormat.PRBM.write(m, 0, 0, null, null, null, 0, prbmOut);

        byte[] bmtNoHalo = bmtNoHaloOut.toByteArray();
        byte[] bmtHalo = bmtHaloOut.toByteArray();
        byte[] prbm = prbmOut.toByteArray();

        // Check BMT\x01 magic + 19-byte header
        assertEquals('B', bmtHalo[0]);
        assertEquals('M', bmtHalo[1]);
        assertEquals('T', bmtHalo[2]);
        assertEquals(1, bmtHalo[3] & 0xFF);
        assertEquals(0x07, bmtHalo[4] & 0xFF);
        ByteBuffer hb = ByteBuffer.wrap(bmtHalo).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(14, hb.getInt(7)); // totalQuads
        assertEquals(9, hb.getInt(11)); // voxelCount
        assertTrue(bmtHalo.length > bmtNoHalo.length, "halo bytes must be appended");

        // Check HiresFormat.PRBM writes genuine upstream PRBM v1
        assertEquals(1, prbm[0] & 0xFF);

        // Dump fixtures for Node.js BMTLoader + PRBMLoader verification
        Path outDir = Path.of("/tmp/bmt_v1_test");
        Files.createDirectories(outDir);
        Files.write(outDir.resolve("no_halo.bmt"), bmtNoHalo);
        Files.write(outDir.resolve("with_halo.bmt"), bmtHalo);
        Files.write(outDir.resolve("upstream.prbm"), prbm);
    }

    @Test
    public void testVariantSetEqualWeightYRot4AndA2Parity() throws IOException {
        ResourcePath<Model> mPath = new ResourcePath<>("minecraft:block/grass_block");
        VariantSet valid = new VariantSet(
                new Variant(mPath, 0, 0, 0),
                new Variant(mPath, 0, 90, 0),
                new Variant(mPath, 0, 180, 0),
                new Variant(mPath, 0, 270, 0)
        );
        assertTrue(valid.isEqualWeightYRot4());
        for (Variant v : valid.getVariants()) {
            assertTrue(v.isRandomYRot4());
        }

        int anchorX = -128, anchorZ = 256;
        int[][] uvBase = {{0, 0}, {0, 1}, {1, 1}, {1, 0}};
        ArrayTileModel m = new ArrayTileModel(32);
        int[][] coords = {{0, -64, 0}, {3, 64, 7}, {15, 128, 31}, {127, 319, 127}};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < coords.length; i++) {
            int bx = coords[i][0], by = coords[i][1], bz = coords[i][2];
            int rot = VariantSet.yRotStep(anchorX + bx, by, anchorZ + bz);
            if (i > 0) sb.append(',');
            sb.append(rot);
            int f = m.add(2);
            m.setPositions(f,     bx, by + 1, bz,  bx, by + 1, bz + 1,  bx + 1, by + 1, bz + 1);
            m.setPositions(f + 1, bx, by + 1, bz,  bx + 1, by + 1, bz + 1,  bx + 1, by + 1, bz);
            m.setUvs(f,
                    uvBase[rot & 3][0], uvBase[rot & 3][1],
                    uvBase[(rot + 1) & 3][0], uvBase[(rot + 1) & 3][1],
                    uvBase[(rot + 2) & 3][0], uvBase[(rot + 2) & 3][1]);
            m.setUvs(f + 1,
                    uvBase[rot & 3][0], uvBase[rot & 3][1],
                    uvBase[(rot + 2) & 3][0], uvBase[(rot + 2) & 3][1],
                    uvBase[(rot + 3) & 3][0], uvBase[(rot + 3) & 3][1]);
            m.setAOs(f, 1f, 1f, 1f); m.setAOs(f + 1, 1f, 1f, 1f);
            m.setColor(f, 1f, 1f, 1f); m.setColor(f + 1, 1f, 1f, 1f);
            m.setBlocklight(f, 0); m.setBlocklight(f + 1, 0);
            m.setSunlight(f, 15); m.setSunlight(f + 1, 15);
            m.setMaterialIndex(f, 3); m.setMaterialIndex(f + 1, 3);
            m.setOccluder(f, true); m.setOccluder(f + 1, true);
            m.setRandomYRot4(f, true); m.setRandomYRot4(f + 1, true);
        }

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (BMTWriter w = new BMTWriter(baos, true)) {
            w.write(m, anchorX, anchorZ);
        }
        Path outDir = Path.of("/tmp/bmt_v1_test");
        Files.createDirectories(outDir);
        Files.write(outDir.resolve("a2_parity.bmt"), baos.toByteArray());
        Files.writeString(outDir.resolve("a2_expected_rots.txt"), sb.toString());
    }

}
