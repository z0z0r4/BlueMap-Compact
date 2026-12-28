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

public class PRBMWriterV4Test {

    private static void addUnitFace(ArrayTileModel m, int dir, int bx, int by, int bz, int mat,
                                    int sl, int bl, boolean occ, float ao0, float ao1, float ao2, float ao3) {
        // Base CCW corners per dir matching DIR_CORNERS in PRBMWriter
        float[][] c = switch (dir) {
            case 0 -> new float[][]{{bx + 1, by, bz}, {bx + 1, by + 1, bz}, {bx + 1, by + 1, bz + 1}, {bx + 1, by, bz + 1}}; // +X
            case 1 -> new float[][]{{bx, by, bz}, {bx, by, bz + 1}, {bx, by + 1, bz + 1}, {bx, by + 1, bz}}; // -X
            case 2 -> new float[][]{{bx, by + 1, bz}, {bx, by + 1, bz + 1}, {bx + 1, by + 1, bz + 1}, {bx + 1, by + 1, bz}}; // +Y
            case 3 -> new float[][]{{bx, by, bz}, {bx + 1, by, bz}, {bx + 1, by, bz + 1}, {bx, by, bz + 1}}; // -Y
            case 4 -> new float[][]{{bx, by, bz + 1}, {bx + 1, by, bz + 1}, {bx + 1, by + 1, bz + 1}, {bx, by + 1, bz + 1}}; // +Z
            default -> new float[][]{{bx, by, bz}, {bx, by + 1, bz}, {bx + 1, by + 1, bz}, {bx + 1, by, bz}}; // -Z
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

    private static ArrayTileModel buildFixture() {
        ArrayTileModel m = new ArrayTileModel(32);
        // All 6 axis directions (+X,-X,+Y,-Y,+Z,-Z) -> ALL 6 must promote to Class A in v5!
        for (int dir = 0; dir < 6; dir++) {
            addUnitFace(m, dir, 4, 64, 4, 2, 15, 0, true, 1f, 0.75f, 0.5f, 0.25f);
        }
        // Adjacent occluder block at (5,65,4) so corner of +Y face at (4,64,4) gets real AO
        addUnitFace(m, 2, 5, 65, 4, 2, 15, 0, true, 1f, 1f, 1f, 1f);
        // Non-occluding glass +Y face
        addUnitFace(m, 2, 8, 64, 4, 5, 14, 3, false, 1f, 1f, 1f, 1f);
        // 4 identical-shape plants at negative Y, normal Y, high Y (319) with 0x10 randomOffset flag
        addCrossQuad(m, 0, -64, 0, 9, 15 | 0x10, 0.4f, 0.7f, 0.2f);
        addCrossQuad(m, 5,  65, 3, 9, 14 | 0x10, 0.5f, 0.8f, 0.3f);
        addCrossQuad(m, 12, 65, 9, 9, 15 | 0x10, 0.4f, 0.7f, 0.2f);
        addCrossQuad(m, 31, 319, 31, 9, 13 | 0x10, 0.3f, 0.6f, 0.1f);
        m.sort();
        return m;
    }

    @Test
    public void testV4CompactAndLosslessModes() throws IOException {
        ArrayTileModel m = buildFixture();

        // Compact mode (clientAo = true)
        ByteArrayOutputStream compactOut = new ByteArrayOutputStream();
        try (PRBMWriter w = new PRBMWriter(compactOut, true)) {
            w.write(m);
        }
        byte[] compact = compactOut.toByteArray();
        ByteBuffer cb = ByteBuffer.wrap(compact).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(4, compact[0] & 0xFF);
        assertEquals(0x07, compact[1] & 0xFF); // clientAO | compactLC | compactTmpl
        int palCount = cb.getShort(2) & 0xFFFF;
        int totalQuadsC = cb.getInt(4);
        int voxelCountC = cb.getInt(8);
        int sigCountC = cb.getInt(12);
        assertEquals(12, totalQuadsC); // 8 unit faces + 4 plants
        assertEquals(7, voxelCountC);  // 6 dirs at (4,64,4) fold into 1 voxel + (5,65,4) + (8,64,4) + 4 plants!
        assertTrue(sigCountC >= 3 && sigCountC <= 7, "unexpected sigCount=" + sigCountC);
        assertTrue(palCount >= 1);

        // Lossless mode (clientAo = false)
        ByteArrayOutputStream lossOut = new ByteArrayOutputStream();
        try (PRBMWriter w = new PRBMWriter(lossOut, false)) {
            w.write(m);
        }
        byte[] lossless = lossOut.toByteArray();
        ByteBuffer lb = ByteBuffer.wrap(lossless).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(4, lossless[0] & 0xFF);
        assertEquals(0x00, lossless[1] & 0xFF); // lossless: clientAO=0, compactLC=0, compactTmpl=0
        assertEquals(12, lb.getInt(4));
        assertEquals(7, lb.getInt(8));
        assertTrue(compact.length < lossless.length, "compact should be strictly smaller than lossless");

        // Dump fixture for Node.js PRBMLoader.js round-trip verification
        Path outDir = Path.of("/tmp/prbm_v4_test");
        Files.createDirectories(outDir);
        Files.write(outDir.resolve("compact.prbm"), compact);
        Files.write(outDir.resolve("lossless.prbm"), lossless);
    }

    @Test
    public void testVariantSetEqualWeightYRot4Detection() {
        ResourcePath<Model> m = new ResourcePath<>("minecraft:block/grass_block");
        VariantSet valid = new VariantSet(
                new Variant(m, 0, 0, 0),
                new Variant(m, 0, 90, 0),
                new Variant(m, 0, 180, 0),
                new Variant(m, 0, 270, 0)
        );
        assertTrue(valid.isEqualWeightYRot4());
        for (Variant v : valid.getVariants()) {
            assertTrue(v.isRandomYRot4());
        }

        // Reject unequal weight / x-rot / uvlock
        VariantSet badWeight = new VariantSet(
                new Variant(m, 0, 0, 0, false, 2.0),
                new Variant(m, 0, 90, 0, false, 1.0),
                new Variant(m, 0, 180, 0, false, 1.0),
                new Variant(m, 0, 270, 0, false, 1.0)
        );
        assertEquals(false, badWeight.isEqualWeightYRot4());

        VariantSet badXRot = new VariantSet(
                new Variant(m, 0, 0, 0),
                new Variant(m, 0, 90, 0),
                new Variant(m, 180, 180, 0),
                new Variant(m, 0, 270, 0)
        );
        assertEquals(false, badXRot.isEqualWeightYRot4());
    }

    @Test
    public void testA2RandomYRot4RoundTripWithNegativeCoords() throws IOException {
        int anchorX = -128, anchorZ = 256;
        int[][] uvBase = {{0, 0}, {0, 1}, {1, 1}, {1, 0}};
        ArrayTileModel m = new ArrayTileModel(32);

        // Emit +Y faces with randomYRot4=true and pre-rotated UVs matching VariantSet.yRotStep(wx, wy, wz)
        int[][] coords = {{0, -64, 0}, {3, 64, 7}, {15, 128, 31}, {127, 319, 127}};
        for (int[] c : coords) {
            int bx = c[0], by = c[1], bz = c[2];
            int rot = VariantSet.yRotStep(anchorX + bx, by, anchorZ + bz);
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
        m.sort();

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (PRBMWriter w = new PRBMWriter(baos, true)) {
            w.write(m, anchorX, anchorZ);
        }
        byte[] data = baos.toByteArray();
        // Save fixture for Node.js verification
        int palCount = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getShort(2) & 0xFFFF;
        Path outDir = Path.of("/tmp/prbm_v4_test");
        Files.createDirectories(outDir);
        Files.write(outDir.resolve("a2_parity.prbm"), data);

        // Save expected yRotSteps for Node.js verification
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < coords.length; i++) {
            int[] c = coords[i];
            if (i > 0) sb.append(',');
            sb.append(VariantSet.yRotStep(anchorX + c[0], c[1], anchorZ + c[2]));
        }
        Files.writeString(outDir.resolve("a2_expected_rots.txt"), sb.toString());
        assertTrue(palCount >= 1);
    }

}
