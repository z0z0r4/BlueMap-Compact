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

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@SuppressWarnings("unused")
public class PRBMWriter implements Closeable {

    // Version 3 (L2 / bmt_a):
    //   - Class A full-block axis-aligned 1x1 unit quads: compact SoA face-stream
    //     grouped by (dir, materialIndex), sorted by (plane, v, u), flat delta varints,
    //     1B AO (4x2b exact), 1B light, 1B flags (uvId|diagFlip|hasTint), tile RGB palette.
    //   - Escape stream: lossless 4-vertex implicit-quad layout (L1) for non-unit/angled/flagged quads.
    //   - Client decodes into unified 4-vert/quad TypedArrays + O(1) shared procedural index buffer.
    private static final int FORMAT_VERSION = 3;
    private static final int HEADER_BITS = 0b0_0_0_00111;

    // dir -> {planeAxis, uAxis, vAxis}
    private static final int[][] AXIS_MAP = {
            {0, 2, 1}, // 0: +X
            {0, 2, 1}, // 1: -X
            {1, 0, 2}, // 2: +Y
            {1, 0, 2}, // 3: -Y
            {2, 0, 1}, // 4: +Z
            {2, 0, 1}, // 5: -Z
    };

    // Normalized signed-byte normal for each axis dir (matches writeNormalizedSignedByteValue)
    private static final byte[][] DIR_NORMALS = {
            {127, 0, 0},   // +X
            {-127, 0, 0},  // -X
            {0, 127, 0},   // +Y
            {0, -127, 0},  // -Y
            {0, 0, 127},   // +Z
            {0, 0, -127},  // -Z
    };

    // Base CCW (du, dv) corner order for each dir so (c1-c0) x (c2-c0) points along dir
    private static final int[][][] DIR_CORNERS = {
            {{0, 0}, {0, 1}, {1, 1}, {1, 0}}, // +X
            {{0, 0}, {1, 0}, {1, 1}, {0, 1}}, // -X
            {{0, 0}, {0, 1}, {1, 1}, {1, 0}}, // +Y
            {{0, 0}, {1, 0}, {1, 1}, {0, 1}}, // -Y
            {{0, 0}, {1, 0}, {1, 1}, {0, 1}}, // +Z
            {{0, 0}, {0, 1}, {1, 1}, {1, 0}}, // -Z
    };

    // All 8 axis-aligned unit-square UV mappings (4 rotations x 2 flips) in corner order 0..3
    private static final int[][][] UV_MAPS_8 = {
            {{0, 0}, {0, 1}, {1, 1}, {1, 0}},
            {{0, 1}, {1, 1}, {1, 0}, {0, 0}},
            {{1, 1}, {1, 0}, {0, 0}, {0, 1}},
            {{1, 0}, {0, 0}, {0, 1}, {1, 1}},
            {{0, 0}, {1, 0}, {1, 1}, {0, 1}},
            {{1, 0}, {1, 1}, {0, 1}, {0, 0}},
            {{1, 1}, {0, 1}, {0, 0}, {1, 0}},
            {{0, 1}, {0, 0}, {1, 0}, {1, 1}},
    };

    private final CountingOutputStream out;

    public PRBMWriter(OutputStream out) {
        this.out = new CountingOutputStream(out);
    }

    public void write(ArrayTileModel model) throws IOException {
        QuadData quads = buildQuads(model);

        // Tile RGB color palette: index 0 is always implicit white (255,255,255)
        List<Integer> palette = new ArrayList<>();
        palette.add(0xFFFFFF);
        Map<Integer, Integer> paletteMap = new HashMap<>();
        paletteMap.put(0xFFFFFF, 0);

        List<ClassAQuad> classA = new ArrayList<>(quads.quadCount);
        int[] escapeIdx = new int[quads.quadCount];
        int escCount = 0;

        for (int q = 0; q < quads.quadCount; q++) {
            ClassAQuad ca = tryClassifyClassA(quads, q, palette, paletteMap);
            if (ca != null) {
                classA.add(ca);
            } else {
                escapeIdx[escCount++] = q;
            }
        }

        // Group Class A by (dir, materialIndex), sorted by (plane, v, u)
        classA.sort(Comparator
                .comparingInt((ClassAQuad c) -> c.dir)
                .thenComparingInt(c -> c.mat)
                .thenComparingInt(c -> c.plane)
                .thenComparingInt(c -> c.v)
                .thenComparingInt(c -> c.u));

        List<int[]> caGroups = new ArrayList<>();
        int gi = 0;
        while (gi < classA.size()) {
            int d = classA.get(gi).dir;
            int m = classA.get(gi).mat;
            int start = gi;
            gi++;
            while (gi < classA.size() && classA.get(gi).dir == d && classA.get(gi).mat == m) {
                gi++;
            }
            caGroups.add(new int[] { d, m, gi - start });
        }

        int caCount = classA.size();
        int totalVerts = (caCount + escCount) * 4;

        // --- Header (16 bytes) ---
        out.write(FORMAT_VERSION);
        out.write(HEADER_BITS);
        write3byteValue(totalVerts);
        write3byteValue(0); // implicit quad indices synthesized on client
        write4byteValue(caGroups.size());
        write4byteValue(caCount);

        // --- Color palette ---
        write2byteValue(palette.size());
        if (palette.size() > 1) {
            byte[] palBuf = new byte[(palette.size() - 1) * 3];
            for (int i = 1; i < palette.size(); i++) {
                int rgb = palette.get(i);
                int o = (i - 1) * 3;
                palBuf[o]     = (byte) ((rgb >> 16) & 0xFF);
                palBuf[o + 1] = (byte) ((rgb >> 8) & 0xFF);
                palBuf[o + 2] = (byte) (rgb & 0xFF);
            }
            out.write(palBuf);
        }

        // --- Class A group headers ---
        if (!caGroups.isEmpty()) {
            byte[] gh = new byte[caGroups.size() * 9];
            for (int i = 0; i < caGroups.size(); i++) {
                int[] g = caGroups.get(i);
                int o = i * 9;
                gh[o] = (byte) g[0];
                putIntLE(gh, o + 1, g[1]);
                putIntLE(gh, o + 5, g[2]);
            }
            out.write(gh);
        }

        // --- Class A SoA streams ---
        ByteArrayOutputStream coordsOut = new ByteArrayOutputStream(caCount * 3);
        byte[] aoBuf = new byte[caCount];
        byte[] lightBuf = new byte[caCount];
        byte[] flagsBuf = new byte[caCount];
        ByteArrayOutputStream tintOut = new ByteArrayOutputStream(caCount / 2);

        int idx = 0;
        for (int[] g : caGroups) {
            int count = g[2];
            int prevP = 0, prevV = 0, prevU = 0;
            for (int k = 0; k < count; k++) {
                ClassAQuad c = classA.get(idx);
                writeSVarint(coordsOut, c.plane - prevP);
                writeSVarint(coordsOut, c.v - prevV);
                writeSVarint(coordsOut, c.u - prevU);
                prevP = c.plane;
                prevV = c.v;
                prevU = c.u;

                aoBuf[idx] = (byte) c.aoByte;
                lightBuf[idx] = (byte) c.lightByte;
                int flags = (c.uvId & 0x07) | ((c.diagFlip & 0x01) << 3);
                if (c.colorIdx != 0) {
                    flags |= 0x10;
                    tintOut.write(c.colorIdx & 0xFF);
                }
                flagsBuf[idx] = (byte) flags;
                idx++;
            }
        }

        byte[] coordsBytes = coordsOut.toByteArray();
        write4byteValue(coordsBytes.length);
        out.write(coordsBytes);
        out.write(aoBuf);
        out.write(lightBuf);
        out.write(flagsBuf);
        byte[] tintBytes = tintOut.toByteArray();
        write4byteValue(tintBytes.length);
        out.write(tintBytes);

        // --- Escape stream (L1 4-vertex implicit quads, sorted/grouped by materialIndex) ---
        if (escCount == 0) {
            write4byteValue(0);
            write4byteValue(0);
            return;
        }

        // Preserve existing order within materialIndex (ArrayTileModel is already sorted by material)
        List<int[]> escGroups = new ArrayList<>();
        int lastMat = quads.materialIndex[escapeIdx[0]];
        int gs = 0;
        for (int i = 1; i < escCount; i++) {
            int m = quads.materialIndex[escapeIdx[i]];
            if (m != lastMat) {
                escGroups.add(new int[] { lastMat, i - gs });
                gs = i;
                lastMat = m;
            }
        }
        escGroups.add(new int[] { lastMat, escCount - gs });

        write4byteValue(escCount);
        write4byteValue(escGroups.size());
        byte[] egh = new byte[escGroups.size() * 8];
        for (int i = 0; i < escGroups.size(); i++) {
            int[] g = escGroups.get(i);
            putIntLE(egh, i * 8, g[0]);
            putIntLE(egh, i * 8 + 4, g[1]);
        }
        out.write(egh);

        // Escape SoA attributes
        byte[] ePos = new byte[escCount * 48];
        byte[] eNrm = new byte[escCount * 12];
        byte[] eCol = new byte[escCount * 12];
        byte[] eUv  = new byte[escCount * 32];
        byte[] eAo  = new byte[escCount * 4];
        byte[] eBl  = new byte[escCount * 4];
        byte[] eSl  = new byte[escCount * 4];

        for (int i = 0; i < escCount; i++) {
            int q = escapeIdx[i];
            int qp = q * 12;
            int ep = i * 48;
            for (int k = 0; k < 12; k++) {
                putIntLE(ePos, ep + k * 4, Float.floatToIntBits(quads.position[qp + k]));
            }
            int qu = q * 8;
            int eu = i * 32;
            for (int k = 0; k < 8; k++) {
                putIntLE(eUv, eu + k * 4, Float.floatToIntBits(quads.uv[qu + k]));
            }
            int qn = q * 3, en = i * 12;
            byte nx = quads.normal[qn], ny = quads.normal[qn + 1], nz = quads.normal[qn + 2];
            byte cr = quads.color[qn], cg = quads.color[qn + 1], cb = quads.color[qn + 2];
            for (int v = 0; v < 4; v++) {
                eNrm[en + v * 3]     = nx;
                eNrm[en + v * 3 + 1] = ny;
                eNrm[en + v * 3 + 2] = nz;
                eCol[en + v * 3]     = cr;
                eCol[en + v * 3 + 1] = cg;
                eCol[en + v * 3 + 2] = cb;
            }
            int qa = q * 4, ea = i * 4;
            System.arraycopy(quads.ao, qa, eAo, ea, 4);
            byte blv = quads.blocklight[q];
            byte slv = quads.sunlight[q];
            eBl[ea] = blv; eBl[ea + 1] = blv; eBl[ea + 2] = blv; eBl[ea + 3] = blv;
            eSl[ea] = slv; eSl[ea + 1] = slv; eSl[ea + 2] = slv; eSl[ea + 3] = slv;
        }

        out.write(ePos);
        out.write(eNrm);
        out.write(eCol);
        out.write(eUv);
        out.write(eAo);
        out.write(eBl);
        out.write(eSl);
    }

    @Override
    public void close() throws IOException {
        out.close();
    }

    private static final class ClassAQuad {
        final int dir;
        final int mat;
        final int plane;
        final int u;
        final int v;
        final int aoByte;
        final int lightByte;
        final int uvId;
        final int diagFlip;
        final int colorIdx;

        ClassAQuad(int dir, int mat, int plane, int u, int v,
                   int aoByte, int lightByte, int uvId, int diagFlip, int colorIdx) {
            this.dir = dir;
            this.mat = mat;
            this.plane = plane;
            this.u = u;
            this.v = v;
            this.aoByte = aoByte;
            this.lightByte = lightByte;
            this.uvId = uvId;
            this.diagFlip = diagFlip;
            this.colorIdx = colorIdx;
        }
    }

    private static ClassAQuad tryClassifyClassA(QuadData quads, int q,
                                                List<Integer> palette, Map<Integer, Integer> paletteMap) {
        // Must be a non-degenerate quad
        int qp = q * 12;
        if (quads.position[qp + 6] == quads.position[qp + 9] &&
            quads.position[qp + 7] == quads.position[qp + 10] &&
            quads.position[qp + 8] == quads.position[qp + 11]) {
            return null;
        }

        // Preserve any extended sunlight flags (e.g. bit 4 randomOffset) in Escape stream
        int sl = quads.sunlight[q] & 0xFF;
        int bl = quads.blocklight[q] & 0xFF;
        if (sl > 15 || bl > 15) return null;

        // Exact axis-aligned normal?
        int qn = q * 3;
        byte nx = quads.normal[qn], ny = quads.normal[qn + 1], nz = quads.normal[qn + 2];
        int dir = matchAxisDir(nx, ny, nz);
        if (dir < 0) return null;

        int ac = AXIS_MAP[dir][0];
        int au = AXIS_MAP[dir][1];
        int av = AXIS_MAP[dir][2];

        float p0 = quads.position[qp + ac];
        float uMin = Float.POSITIVE_INFINITY, uMax = Float.NEGATIVE_INFINITY;
        float vMin = Float.POSITIVE_INFINITY, vMax = Float.NEGATIVE_INFINITY;
        for (int k = 0; k < 4; k++) {
            float cp = quads.position[qp + k * 3 + ac];
            float cu = quads.position[qp + k * 3 + au];
            float cv = quads.position[qp + k * 3 + av];
            if (Math.abs(cp - p0) > 1e-4f) return null;
            if (cu < uMin) uMin = cu;
            if (cu > uMax) uMax = cu;
            if (cv < vMin) vMin = cv;
            if (cv > vMax) vMax = cv;
        }
        if (!isIntGrid(p0) || !isIntGrid(uMin) || !isIntGrid(vMin)) return null;
        if (Math.abs((uMax - uMin) - 1.0f) > 1e-4f || Math.abs((vMax - vMin) - 1.0f) > 1e-4f) return null;

        int plane = Math.round(p0);
        int u0 = Math.round(uMin);
        int v0 = Math.round(vMin);

        // Check that vertex 0..3 matches either base CCW corner order (diagFlip=0)
        // or cyclic-shifted corner order (diagFlip=1), and verify exact 2-bit AO levels + {0,1} UVs.
        int[][] baseCorners = DIR_CORNERS[dir];
        int diagFlip = -1;
        int startShift = -1;

        int du0 = Math.round(quads.position[qp + au] - uMin);
        int dv0 = Math.round(quads.position[qp + av] - vMin);
        for (int s = 0; s < 4; s++) {
            if (baseCorners[s][0] == du0 && baseCorners[s][1] == dv0) {
                startShift = s;
                break;
            }
        }
        if (startShift < 0) return null;

        // Verify exact cyclic corner sequence matches DIR_CORNERS[dir] shifted by startShift
        for (int k = 0; k < 4; k++) {
            int expectedU = baseCorners[(startShift + k) & 3][0];
            int expectedV = baseCorners[(startShift + k) & 3][1];
            float actualU = quads.position[qp + k * 3 + au] - uMin;
            float actualV = quads.position[qp + k * 3 + av] - vMin;
            if (Math.abs(actualU - expectedU) > 1e-4f || Math.abs(actualV - expectedV) > 1e-4f) {
                return null;
            }
        }
        // Encode startShift (0..3) in 2 bits? Wait: we only need diagFlip (0/1) if we reconstruct
        // shifted by 1 for diagFlip=1, OR store 2-bit startShift! Let's encode startShift directly:
        // Actually in a unit quad, shift 0 and 2 share diagonal (0,2); shift 1 and 3 share (1,3).
        // Checking whether vertex 0 starts at baseCorners[0] vs [1] vs [2] vs [3]:
        // Using exact startShift preserves original triangle split AND vertex order bit-for-bit!
        // For compact flags byte: bits 0..2 = uvId (0..7), bit 3 = diagFlip (startShift & 1), bit 4 = hasTint.
        // We emit corners starting at shift 0 (diagFlip=0) or shift 1 (diagFlip=1), remapping AO & UV accordingly!
        diagFlip = startShift & 1;
        int emitOffset = (startShift - diagFlip) & 3; // 0 or 2

        int qa = q * 4;
        int qu = q * 8;
        int[] mappedUv = new int[8];
        int aoByte = 0;
        for (int m = 0; m < 4; m++) {
            int srcK = (m + (4 - emitOffset)) & 3;
            int aoVal = quads.ao[qa + srcK] & 0xFF;
            int ao2 = aoTo2Bits(aoVal);
            if (ao2 < 0) return null;
            aoByte |= (ao2 << (m * 2));

            float fu = quads.uv[qu + srcK * 2];
            float fv = quads.uv[qu + srcK * 2 + 1];
            if (!isIntGrid(fu) || !isIntGrid(fv)) return null;
            int iu = Math.round(fu), iv = Math.round(fv);
            if ((iu != 0 && iu != 1) || (iv != 0 && iv != 1)) return null;
            mappedUv[m * 2] = iu;
            mappedUv[m * 2 + 1] = iv;
        }

        int uvId = matchUvMap8(mappedUv);
        if (uvId < 0) return null;

        int rgb = ((quads.color[qn] & 0xFF) << 16) |
                  ((quads.color[qn + 1] & 0xFF) << 8) |
                  (quads.color[qn + 2] & 0xFF);
        Integer cidx = paletteMap.get(rgb);
        if (cidx == null) {
            if (palette.size() >= 256) return null; // keep 1-byte palette index exact
            cidx = palette.size();
            palette.add(rgb);
            paletteMap.put(rgb, cidx);
        }

        int lightByte = ((sl & 0x0F) << 4) | (bl & 0x0F);
        return new ClassAQuad(dir, quads.materialIndex[q], plane, u0, v0, aoByte, lightByte, uvId, diagFlip, cidx);
    }

    private static int matchAxisDir(byte nx, byte ny, byte nz) {
        if (nx == 127 && ny == 0 && nz == 0) return 0;
        if (nx == -127 && ny == 0 && nz == 0) return 1;
        if (nx == 0 && ny == 127 && nz == 0) return 2;
        if (nx == 0 && ny == -127 && nz == 0) return 3;
        if (nx == 0 && ny == 0 && nz == 127) return 4;
        if (nx == 0 && ny == 0 && nz == -127) return 5;
        return -1;
    }

    private static boolean isIntGrid(float v) {
        return Math.abs(v - Math.round(v)) <= 1e-4f;
    }

    private static int aoTo2Bits(int ao) {
        return switch (ao) {
            case 63 -> 0;
            case 127 -> 1;
            case 191 -> 2;
            case 255 -> 3;
            default -> -1;
        };
    }

    private static int matchUvMap8(int[] uv8) {
        for (int id = 0; id < 8; id++) {
            int[][] m = UV_MAPS_8[id];
            if (m[0][0] == uv8[0] && m[0][1] == uv8[1] &&
                m[1][0] == uv8[2] && m[1][1] == uv8[3] &&
                m[2][0] == uv8[4] && m[2][1] == uv8[5] &&
                m[3][0] == uv8[6] && m[3][1] == uv8[7]) {
                return id;
            }
        }
        return -1;
    }

    // --- L1 quad pairing (shared by both Class A classification and Escape stream) ---

    private static final class QuadData {
        final int quadCount;
        final float[] position;
        final byte[] normal;
        final byte[] color;
        final float[] uv;
        final byte[] ao;
        final byte[] blocklight;
        final byte[] sunlight;
        final int[] materialIndex;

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

    private static void writeSVarint(ByteArrayOutputStream dst, int n) {
        int z = (n << 1) ^ (n >> 31);
        while ((z & ~0x7F) != 0) {
            dst.write((z & 0x7F) | 0x80);
            z >>>= 7;
        }
        dst.write(z);
    }

    private static void putIntLE(byte[] buf, int o, int v) {
        buf[o]     = (byte) (v & 0xFF);
        buf[o + 1] = (byte) ((v >> 8) & 0xFF);
        buf[o + 2] = (byte) ((v >> 16) & 0xFF);
        buf[o + 3] = (byte) ((v >> 24) & 0xFF);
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
