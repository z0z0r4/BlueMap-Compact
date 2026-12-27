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
package de.bluecolored.bluemap.core.map.hires;

import de.bluecolored.bluemap.core.util.math.VectorM3f;
import de.bluecolored.bluemap.core.util.stream.CountingOutputStream;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

@SuppressWarnings("unused")
public class PRBMWriter implements Closeable {

    // Version 2: implicit per-quad indexing (4 vertices per quad stored, no index buffer on wire).
    // Client synthesizes indices (0,1,2,0,2,3) per quad. Material groups use index units (quad * 6).
    private static final int FORMAT_VERSION = 2;
    private static final int HEADER_BITS = 0b0_0_0_00111; // indexed (no on wire) _ indices-type (-) _ endianness (little) _ attribute-nr (7)

    private static final int ATTRIBUTE_TYPE_FLOAT = 0;
    private static final int ATTRIBUTE_TYPE_INTEGER = 1 << 7;

    private static final int ATTRIBUTE_NOT_NORMALIZED = 0;
    private static final int ATTRIBUTE_NORMALIZED = 1 << 6;

    private static final int ATTRIBUTE_CARDINALITY_SCALAR = 0;
    private static final int ATTRIBUTE_CARDINALITY_2D_VEC = 1 << 4;
    private static final int ATTRIBUTE_CARDINALITY_3D_VEC = 2 << 4;
    private static final int ATTRIBUTE_CARDINALITY_4D_VEC = 3 << 4;

    private static final int ATTRIBUTE_ENCODING_SIGNED_32BIT_FLOAT = 1;
    private static final int ATTRIBUTE_ENCODING_SIGNED_8BIT_INT = 3;
    private static final int ATTRIBUTE_ENCODING_SIGNED_16BIT_INT = 4;
    private static final int ATTRIBUTE_ENCODING_SIGNED_32BIT_INT = 6;
    private static final int ATTRIBUTE_ENCODING_UNSIGNED_8BIT_INT = 7;
    private static final int ATTRIBUTE_ENCODING_UNSIGNED_16BIT_INT = 8;
    private static final int ATTRIBUTE_ENCODING_UNSIGNED_32BIT_INT = 10;

    private final CountingOutputStream out;

    public PRBMWriter(OutputStream out) {
        this.out = new CountingOutputStream(out);
    }

    public void write(ArrayTileModel model) throws IOException {
        QuadData quads = buildQuads(model);
        int vertCount = quads.quadCount * 4;

        out.write(FORMAT_VERSION); // version - 1 byte
        out.write(HEADER_BITS); // format info - 1 byte
        write3byteValue(vertCount); // number of values (4 per quad) - 3 bytes
        write3byteValue(0); // number of indices (0 on wire; synthesized on client) - 3 bytes

        writePositionArray(quads);
        writeNormalArray(quads);
        writeColorArray(quads);
        writeUvArray(quads);
        writeAoArray(quads);
        writeBlocklightArray(quads);
        writeSunlightArray(quads);

        writeMaterialGroups(quads);
    }

    @Override
    public void close() throws IOException {
        out.close();
    }

    /**
     * Compact intermediate representation holding 4 vertices per emitted quad.
     * Solo triangles are emitted as degenerate quads (A0, A1, A2, A2).
     */
    private static final class QuadData {
        final int quadCount;
        final float[] position;      // quadCount * 12 (4 verts * xyz)
        final byte[] normal;         // quadCount * 3  (normalized signed byte xyz per quad)
        final byte[] color;          // quadCount * 3  (normalized unsigned byte rgb per quad)
        final float[] uv;            // quadCount * 8  (4 verts * uv)
        final byte[] ao;             // quadCount * 4  (normalized unsigned byte per vert)
        final byte[] blocklight;     // quadCount      (signed byte per quad)
        final byte[] sunlight;       // quadCount      (signed byte per quad)
        final int[] materialIndex;   // quadCount      (material per quad)

        QuadData(int quadCount, float[] position, byte[] normal, byte[] color,
                 float[] uv, byte[] ao, byte[] blocklight, byte[] sunlight, int[] materialIndex) {
            this.quadCount = quadCount;
            this.position = position;
            this.normal = normal;
            this.color = color;
            this.uv = uv;
            this.ao = ao;
            this.blocklight = blocklight;
            this.sunlight = sunlight;
            this.materialIndex = materialIndex;
        }
    }

    private static QuadData buildQuads(ArrayTileModel model) {
        int faceCount = model.size;
        float[] pos = model.position;
        float[] col = model.color;
        float[] uv = model.uv;
        float[] ao = model.ao;
        byte[] bl = model.blocklight;
        byte[] sl = model.sunlight;
        int[] mat = model.materialIndex;

        // Upper bound: every face becomes a quad (solo fallback)
        float[] qPos = new float[faceCount * 12];
        byte[] qNrm = new byte[faceCount * 3];
        byte[] qCol = new byte[faceCount * 3];
        float[] qUv = new float[faceCount * 8];
        byte[] qAo = new byte[faceCount * 4];
        byte[] qBl = new byte[faceCount];
        byte[] qSl = new byte[faceCount];
        int[] qMat = new int[faceCount];

        VectorM3f nA = new VectorM3f(0, 0, 0);
        VectorM3f nB = new VectorM3f(0, 0, 0);
        int q = 0;

        int t = 0;
        while (t < faceCount) {
            int piA = t * ArrayTileModel.FI_POSITION;
            calculateSurfaceNormal(
                    pos[piA], pos[piA + 1], pos[piA + 2],
                    pos[piA + 3], pos[piA + 4], pos[piA + 5],
                    pos[piA + 6], pos[piA + 7], pos[piA + 8],
                    nA
            );

            int pairedV0 = -1, pairedV1 = -1, pairedV2 = -1, pairedV3 = -1;
            int tA = t, tB = t + 1;

            if (t + 1 < faceCount && canPairAttributes(t, t + 1, mat, col, bl, sl)) {
                int piB = (t + 1) * ArrayTileModel.FI_POSITION;
                calculateSurfaceNormal(
                        pos[piB], pos[piB + 1], pos[piB + 2],
                        pos[piB + 3], pos[piB + 4], pos[piB + 5],
                        pos[piB + 6], pos[piB + 7], pos[piB + 8],
                        nB
                );

                if (Math.abs(nA.x - nB.x) < 1e-4f &&
                    Math.abs(nA.y - nB.y) < 1e-4f &&
                    Math.abs(nA.z - nB.z) < 1e-4f) {
                    int[] match = findQuadPairing(t, t + 1, pos, uv, ao);
                    if (match != null) {
                        tA = match[0];
                        tB = match[1];
                        pairedV0 = match[2];
                        pairedV1 = match[3];
                        pairedV2 = match[4];
                        pairedV3 = match[5];
                    }
                }
            }

            // Copy face-constant attributes from t
            int ci = t * ArrayTileModel.FI_COLOR;
            int qn = q * 3;
            qNrm[qn]     = (byte) (nA.x * 0x80 - 0.5);
            qNrm[qn + 1] = (byte) (nA.y * 0x80 - 0.5);
            qNrm[qn + 2] = (byte) (nA.z * 0x80 - 0.5);
            qCol[qn]     = (byte) (int) (col[ci] * 0xFF);
            qCol[qn + 1] = (byte) (int) (col[ci + 1] * 0xFF);
            qCol[qn + 2] = (byte) (int) (col[ci + 2] * 0xFF);
            qBl[q] = bl[t * ArrayTileModel.FI_BLOCKLIGHT];
            qSl[q] = sl[t * ArrayTileModel.FI_SUNLIGHT];
            qMat[q] = mat[t * ArrayTileModel.FI_MATERIAL_INDEX];

            int qp = q * 12;
            int qu = q * 8;
            int qa = q * 4;

            if (pairedV0 >= 0) {
                copyVertex(tA * 3 + pairedV0, pos, uv, ao, qp, qu, qa, qPos, qUv, qAo);
                copyVertex(tA * 3 + pairedV1, pos, uv, ao, qp + 3, qu + 2, qa + 1, qPos, qUv, qAo);
                copyVertex(tA * 3 + pairedV2, pos, uv, ao, qp + 6, qu + 4, qa + 2, qPos, qUv, qAo);
                copyVertex(tB * 3 + pairedV3, pos, uv, ao, qp + 9, qu + 6, qa + 3, qPos, qUv, qAo);
                t += 2;
            } else {
                // Fallback: degenerate quad (A0, A1, A2, A2) -> (0,1,2)=(A0,A1,A2), (0,2,3)=(A0,A2,A2)
                copyVertex(t * 3,     pos, uv, ao, qp,     qu,     qa,     qPos, qUv, qAo);
                copyVertex(t * 3 + 1, pos, uv, ao, qp + 3, qu + 2, qa + 1, qPos, qUv, qAo);
                copyVertex(t * 3 + 2, pos, uv, ao, qp + 6, qu + 4, qa + 2, qPos, qUv, qAo);
                copyVertex(t * 3 + 2, pos, uv, ao, qp + 9, qu + 6, qa + 3, qPos, qUv, qAo);
                t += 1;
            }
            q++;
        }

        return new QuadData(q, qPos, qNrm, qCol, qUv, qAo, qBl, qSl, qMat);
    }

    private static boolean canPairAttributes(int a, int b, int[] mat, float[] col, byte[] bl, byte[] sl) {
        if (mat[a * ArrayTileModel.FI_MATERIAL_INDEX] != mat[b * ArrayTileModel.FI_MATERIAL_INDEX]) return false;
        if (bl[a * ArrayTileModel.FI_BLOCKLIGHT] != bl[b * ArrayTileModel.FI_BLOCKLIGHT]) return false;
        if (sl[a * ArrayTileModel.FI_SUNLIGHT] != sl[b * ArrayTileModel.FI_SUNLIGHT]) return false;
        int ca = a * ArrayTileModel.FI_COLOR;
        int cb = b * ArrayTileModel.FI_COLOR;
        return col[ca] == col[cb] && col[ca + 1] == col[cb + 1] && col[ca + 2] == col[cb + 2];
    }

    /**
     * Find a winding-preserving shared opposite-directed edge between triangles t1 and t2.
     * Returns {tA, tB, v0, v1, v2, v3} such that:
     *   (tA.v0, tA.v1, tA.v2) is a cyclic shift of tA
     *   (tA.v0, tA.v2, tB.v3) is a cyclic shift of tB (because tA.v0==tB.j and tA.v2==tB.(j+1)%3)
     */
    private static int[] findQuadPairing(int t1, int t2, float[] pos, float[] uv, float[] ao) {
        int[] r = tryPairOrder(t1, t2, pos, uv, ao);
        if (r != null) return r;
        return tryPairOrder(t2, t1, pos, uv, ao);
    }

    private static int[] tryPairOrder(int tA, int tB, float[] pos, float[] uv, float[] ao) {
        int baseA = tA * 3;
        int baseB = tB * 3;
        for (int i = 0; i < 3; i++) {
            int i2 = (i + 2) % 3;
            for (int j = 0; j < 3; j++) {
                int j1 = (j + 1) % 3;
                if (sameVertex(baseA + i, baseB + j, pos, uv, ao) &&
                    sameVertex(baseA + i2, baseB + j1, pos, uv, ao)) {
                    return new int[] { tA, tB, i, (i + 1) % 3, i2, (j + 2) % 3 };
                }
            }
        }
        return null;
    }

    private static boolean sameVertex(int va, int vb, float[] pos, float[] uv, float[] ao) {
        int pa = va * 3, pb = vb * 3;
        if (Float.floatToIntBits(pos[pa]) != Float.floatToIntBits(pos[pb]) ||
            Float.floatToIntBits(pos[pa + 1]) != Float.floatToIntBits(pos[pb + 1]) ||
            Float.floatToIntBits(pos[pa + 2]) != Float.floatToIntBits(pos[pb + 2])) return false;
        int ua = va * 2, ub = vb * 2;
        if (Float.floatToIntBits(uv[ua]) != Float.floatToIntBits(uv[ub]) ||
            Float.floatToIntBits(uv[ua + 1]) != Float.floatToIntBits(uv[ub + 1])) return false;
        return (int) (ao[va] * 0xFF) == (int) (ao[vb] * 0xFF);
    }

    private static void copyVertex(int srcV, float[] pos, float[] uv, float[] ao,
                                   int dp, int du, int da,
                                   float[] qPos, float[] qUv, byte[] qAo) {
        int sp = srcV * 3;
        qPos[dp]     = pos[sp];
        qPos[dp + 1] = pos[sp + 1];
        qPos[dp + 2] = pos[sp + 2];
        int su = srcV * 2;
        qUv[du]     = uv[su];
        qUv[du + 1] = uv[su + 1];
        qAo[da]     = (byte) (int) (ao[srcV] * 0xFF);
    }

    private void writePositionArray(QuadData quads) throws IOException {
        writeString("position");
        out.write(
                ATTRIBUTE_TYPE_FLOAT |
                ATTRIBUTE_NOT_NORMALIZED |
                ATTRIBUTE_CARDINALITY_3D_VEC |
                ATTRIBUTE_ENCODING_SIGNED_32BIT_FLOAT
        );
        writePadding();

        float[] position = quads.position;
        int len = quads.quadCount * 12;
        byte[] buf = new byte[len * 4];
        for (int i = 0; i < len; i++) {
            int bits = Float.floatToIntBits(position[i]);
            int o = i * 4;
            buf[o]     = (byte) (bits & 0xFF);
            buf[o + 1] = (byte) ((bits >> 8) & 0xFF);
            buf[o + 2] = (byte) ((bits >> 16) & 0xFF);
            buf[o + 3] = (byte) ((bits >> 24) & 0xFF);
        }
        out.write(buf);
    }

    private void writeNormalArray(QuadData quads) throws IOException {
        writeString("normal");
        out.write(
                ATTRIBUTE_TYPE_FLOAT |
                ATTRIBUTE_NORMALIZED |
                ATTRIBUTE_CARDINALITY_3D_VEC |
                ATTRIBUTE_ENCODING_SIGNED_8BIT_INT
        );
        writePadding();

        byte[] normal = quads.normal;
        byte[] buf = new byte[quads.quadCount * 12];
        for (int q = 0; q < quads.quadCount; q++) {
            int s = q * 3, d = q * 12;
            byte nx = normal[s], ny = normal[s + 1], nz = normal[s + 2];
            for (int v = 0; v < 4; v++) {
                buf[d++] = nx;
                buf[d++] = ny;
                buf[d++] = nz;
            }
        }
        out.write(buf);
    }

    private void writeColorArray(QuadData quads) throws IOException {
        writeString("color");
        out.write(
                ATTRIBUTE_TYPE_FLOAT |
                ATTRIBUTE_NORMALIZED |
                ATTRIBUTE_CARDINALITY_3D_VEC |
                ATTRIBUTE_ENCODING_UNSIGNED_8BIT_INT
        );
        writePadding();

        byte[] color = quads.color;
        byte[] buf = new byte[quads.quadCount * 12];
        for (int q = 0; q < quads.quadCount; q++) {
            int s = q * 3, d = q * 12;
            byte r = color[s], g = color[s + 1], b = color[s + 2];
            for (int v = 0; v < 4; v++) {
                buf[d++] = r;
                buf[d++] = g;
                buf[d++] = b;
            }
        }
        out.write(buf);
    }

    private void writeUvArray(QuadData quads) throws IOException {
        writeString("uv");
        out.write(
                ATTRIBUTE_TYPE_FLOAT |
                ATTRIBUTE_NOT_NORMALIZED |
                ATTRIBUTE_CARDINALITY_2D_VEC |
                ATTRIBUTE_ENCODING_SIGNED_32BIT_FLOAT
        );
        writePadding();

        float[] uv = quads.uv;
        int len = quads.quadCount * 8;
        byte[] buf = new byte[len * 4];
        for (int i = 0; i < len; i++) {
            int bits = Float.floatToIntBits(uv[i]);
            int o = i * 4;
            buf[o]     = (byte) (bits & 0xFF);
            buf[o + 1] = (byte) ((bits >> 8) & 0xFF);
            buf[o + 2] = (byte) ((bits >> 16) & 0xFF);
            buf[o + 3] = (byte) ((bits >> 24) & 0xFF);
        }
        out.write(buf);
    }

    private void writeAoArray(QuadData quads) throws IOException {
        writeString("ao");
        out.write(
                ATTRIBUTE_TYPE_FLOAT |
                ATTRIBUTE_NORMALIZED |
                ATTRIBUTE_CARDINALITY_SCALAR |
                ATTRIBUTE_ENCODING_UNSIGNED_8BIT_INT
        );
        writePadding();
        out.write(quads.ao, 0, quads.quadCount * 4);
    }

    private void writeBlocklightArray(QuadData quads) throws IOException {
        writeString("blocklight");
        out.write(
                ATTRIBUTE_TYPE_FLOAT |
                ATTRIBUTE_NOT_NORMALIZED |
                ATTRIBUTE_CARDINALITY_SCALAR |
                ATTRIBUTE_ENCODING_SIGNED_8BIT_INT
        );
        writePadding();

        byte[] bl = quads.blocklight;
        byte[] buf = new byte[quads.quadCount * 4];
        for (int q = 0; q < quads.quadCount; q++) {
            byte v = bl[q];
            int d = q * 4;
            buf[d] = v; buf[d + 1] = v; buf[d + 2] = v; buf[d + 3] = v;
        }
        out.write(buf);
    }

    private void writeSunlightArray(QuadData quads) throws IOException {
        writeString("sunlight");
        out.write(
                ATTRIBUTE_TYPE_FLOAT |
                ATTRIBUTE_NOT_NORMALIZED |
                ATTRIBUTE_CARDINALITY_SCALAR |
                ATTRIBUTE_ENCODING_SIGNED_8BIT_INT
        );
        writePadding();

        byte[] sl = quads.sunlight;
        byte[] buf = new byte[quads.quadCount * 4];
        for (int q = 0; q < quads.quadCount; q++) {
            byte v = sl[q];
            int d = q * 4;
            buf[d] = v; buf[d + 1] = v; buf[d + 2] = v; buf[d + 3] = v;
        }
        out.write(buf);
    }

    private void writeMaterialGroups(QuadData quads) throws IOException {
        writePadding();

        if (quads.quadCount > 0) {
            int[] materialIndex = quads.materialIndex;
            int lastMaterial = materialIndex[0],
                material = lastMaterial,
                groupStart = 0;

            write4byteValue(material);
            write4byteValue(0);

            for (int q = 1; q < quads.quadCount; q++) {
                material = materialIndex[q];
                if (material != lastMaterial) {
                    write4byteValue((q - groupStart) * 6);
                    groupStart = q;
                    write4byteValue(material);
                    write4byteValue(groupStart * 6);
                }
                lastMaterial = material;
            }

            write4byteValue((quads.quadCount - groupStart) * 6);
        }

        write4byteValue(-1);
    }

    private void writePadding() throws IOException {
        int paddingBytes = (int) (-out.getCount() & 0x3);
        for (int i = 0; i < paddingBytes; i++) {
            out.write(0);
        }
    }

    private void write2byteValue(int value) throws IOException {
        if (value > 0xFFFF) throw new IOException("Value too high: " + value);
        out.write(value & 0xFF);
        out.write((value >> 8) & 0xFF);
    }

    private void write3byteValue(int value) throws IOException {
        if (value > 0xFFFFFF) throw new IOException("Value too high: " + value);
        out.write(value & 0xFF);
        out.write((value >> 8) & 0xFF);
        out.write((value >> 16) & 0xFF);
    }

    private void write4byteValue(int value) throws IOException {
        out.write(value & 0xFF);
        out.write((value >> 8) & 0xFF);
        out.write((value >> 16) & 0xFF);
        out.write((value >> 24) & 0xFF);
    }

    private void writeFloat(float value) throws IOException {
        write4byteValue(Float.floatToIntBits(value));
    }

    private void writeNormalizedSignedByteValue(float value) throws IOException {
        byte normalized = (byte) (value * 0x80 - 0.5);
        out.write(normalized & 0xFF);
    }

    private void writeNormalizedUnsignedByteValue(float value) throws IOException {
        int normalized = (int) (value * 0xFF);
        out.write(normalized & 0xFF);
    }

    private void writeString(String value) throws IOException {
        out.write(value.getBytes(StandardCharsets.US_ASCII));
        out.write(0);
    }

    private static void calculateSurfaceNormal(
            float p1x, float p1y, float p1z,
            float p2x, float p2y, float p2z,
            float p3x, float p3y, float p3z,
            VectorM3f target
    ) {
        p2x -= p1x; p2y -= p1y; p2z -= p1z;
        p3x -= p1x; p3y -= p1y; p3z -= p1z;

        target.x = p2y * p3z - p2z * p3y;
        target.y = p2z * p3x - p2x * p3z;
        target.z = p2x * p3y - p2y * p3x;

        target.normalize();
    }

}
