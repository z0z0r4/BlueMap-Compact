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

import de.bluecolored.bluemap.core.resources.pack.resourcepack.blockstate.VariantSet;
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

    // PRBM v4 (self-contained per tile, Voxel-Column + Folded sig_dict):
    //   - Header (16 bytes):
    //       u8 version=4, u8 modeFlags, u16 palCount (LE),
    //       u32 totalQuads (LE), u32 voxelCount (LE), u32 sigCount (LE)
    //     modeFlags:
    //       0x01: clientAO (omit AO stream, JS reconstructs from exact Java occluder bit)
    //       0x02: compactLC (3-bit light + 6-bit tint + A1 diag canonicalization)
    //       0x04: compactTmpl (i16 1/256 pos + i16 1/4096 uv; 0 = f32 lossless)
    //   - Voxels sorted by (bz, bx, by); (bx, by, bz) encoded ONCE per occupied voxel!
    //   - Per-tile sig_dict folds Class-A (dir, uvId, diagFlip, randYRot4, mat, hasTint)
    //     + Escape (tid, hasTint) + 1-bit exact Java isOccluder flag (0 separate ca_flags stream!).
    //   - Fixes matchAxisDir so -128 signed-byte normals (-X/-Y/-Z) promote to Class A.
    //   - Preserves sunlight 0x10 randomOffset in Escape tmplFlags bit 2 (immune to light quant).
    //   - Elides Escape template normals whenever identical to planar cross product (v1-v0)x(v2-v0).
    private static final int FORMAT_VERSION = 4;
    private static final int MODE_CLIENT_AO = 0x01;
    private static final int MODE_COMPACT_LIGHT_COLOR = 0x02;
    private static final int MODE_COMPACT_TEMPLATES = 0x04;

    private static final int[][] AXIS_MAP = {
            {0, 2, 1}, // 0: +X
            {0, 2, 1}, // 1: -X
            {1, 0, 2}, // 2: +Y
            {1, 0, 2}, // 3: -Y
            {2, 0, 1}, // 4: +Z
            {2, 0, 1}, // 5: -Z
    };

    private static final int[][][] DIR_CORNERS = {
            {{0, 0}, {0, 1}, {1, 1}, {1, 0}}, // +X
            {{0, 0}, {1, 0}, {1, 1}, {0, 1}}, // -X
            {{0, 0}, {0, 1}, {1, 1}, {1, 0}}, // +Y
            {{0, 0}, {1, 0}, {1, 1}, {0, 1}}, // -Y
            {{0, 0}, {1, 0}, {1, 1}, {0, 1}}, // +Z
            {{0, 0}, {0, 1}, {1, 1}, {1, 0}}, // -Z
    };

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
    private final boolean clientAo;

    public PRBMWriter(OutputStream out) {
        this(out, true);
    }

    public PRBMWriter(OutputStream out, boolean clientAo) {
        this.out = new CountingOutputStream(out);
        this.clientAo = clientAo;
    }

    public void write(ArrayTileModel model) throws IOException {
        write(model, 0, 0);
    }

    public void write(ArrayTileModel model, int anchorX, int anchorZ) throws IOException {
        QuadData quads = buildQuads(model);
        boolean compactLC = clientAo;

        // Shared RGB palette: index 0 is always implicit white (255, 255, 255)
        List<Integer> palette = new ArrayList<>();
        palette.add(0xFFFFFF);
        Map<Integer, Integer> paletteMap = new HashMap<>();
        paletteMap.put(0xFFFFFF, 0);

        // Voxel bucket map keyed by packed (bx, by, bz)
        Map<Long, VoxelBucket> voxelMap = new HashMap<>(Math.max(16, quads.quadCount / 2));

        // Escape template table
        List<float[]> tmplPosList = new ArrayList<>();
        List<float[]> tmplUvList = new ArrayList<>();
        List<byte[]> tmplNrmList = new ArrayList<>();
        List<Integer> tmplMatList = new ArrayList<>();
        List<Integer> tmplFlagsList = new ArrayList<>();
        Map<TemplateKey, Integer> tmplMap = new HashMap<>();
        boolean canQuantTmpl = compactLC;
        VectorM3f pNorm = new VectorM3f(0, 0, 0);

        int totalCa = 0;
        int totalEsc = 0;

        for (int q = 0; q < quads.quadCount; q++) {
            ClassAQuad ca = tryClassifyClassA(quads, q, anchorX, anchorZ, palette, paletteMap, compactLC);
            if (ca != null) {
                long key = packVoxelKey(ca.bx, ca.by, ca.bz);
                VoxelBucket vb = voxelMap.get(key);
                if (vb == null) {
                    vb = new VoxelBucket(ca.bx, ca.by, ca.bz);
                    voxelMap.put(key, vb);
                }
                if (ca.occluder) vb.occluder = true;
                vb.addCa(ca);
                totalCa++;
                continue;
            }

            // Escape quad -> deduplicated local template grouped into owning voxel (bx, by, bz)
            int qp = q * 12;
            int qu = q * 8;
            int qn = q * 3;
            float cx = (quads.position[qp] + quads.position[qp + 3] + quads.position[qp + 6] + quads.position[qp + 9]) * 0.25f;
            float cy = (quads.position[qp + 1] + quads.position[qp + 4] + quads.position[qp + 7] + quads.position[qp + 10]) * 0.25f;
            float cz = (quads.position[qp + 2] + quads.position[qp + 5] + quads.position[qp + 8] + quads.position[qp + 11]) * 0.25f;
            int bx = (int) Math.floor(cx);
            int by = (int) Math.floor(cy);
            int bz = (int) Math.floor(cz);

            int[] lposBits = new int[12];
            float[] lpos = new float[12];
            for (int v = 0; v < 4; v++) {
                float lx = quads.position[qp + v * 3] - bx;
                float ly = quads.position[qp + v * 3 + 1] - by;
                float lz = quads.position[qp + v * 3 + 2] - bz;
                lpos[v * 3] = lx;
                lpos[v * 3 + 1] = ly;
                lpos[v * 3 + 2] = lz;
                lposBits[v * 3] = Math.round(lx * (compactLC ? 256f : 10000f));
                lposBits[v * 3 + 1] = Math.round(ly * (compactLC ? 256f : 10000f));
                lposBits[v * 3 + 2] = Math.round(lz * (compactLC ? 256f : 10000f));
                if (canQuantTmpl && (Math.abs(lx) > 127.0f || Math.abs(ly) > 127.0f || Math.abs(lz) > 127.0f)) {
                    canQuantTmpl = false;
                }
            }

            int[] uvBits = new int[8];
            float[] uvCopy = new float[8];
            for (int k = 0; k < 8; k++) {
                float fv = quads.uv[qu + k];
                uvCopy[k] = fv;
                uvBits[k] = compactLC ? Math.round(fv * 4096f) : Float.floatToRawIntBits(fv);
                if (canQuantTmpl && Math.abs(fv) > 7.99f) {
                    canQuantTmpl = false;
                }
            }

            int mat = quads.materialIndex[q];
            byte nx = quads.normal[qn], ny = quads.normal[qn + 1], nz = quads.normal[qn + 2];
            boolean isOcc = quads.occluder[q];
            boolean isRandOff = ((quads.sunlight[q] & 0x10) != 0);
            int tFlags = (isOcc ? 0x02 : 0) | (isRandOff ? 0x04 : 0);

            TemplateKey tkey = new TemplateKey(mat, tFlags, nx, ny, nz, lposBits, uvBits);
            Integer tid = tmplMap.get(tkey);
            if (tid == null) {
                calculateSurfaceNormal(
                        lpos[0], lpos[1], lpos[2],
                        lpos[3], lpos[4], lpos[5],
                        lpos[6], lpos[7], lpos[8],
                        pNorm
                );
                byte pnx = (byte) (pNorm.x * 0x80 - 0.5);
                byte pny = (byte) (pNorm.y * 0x80 - 0.5);
                byte pnz = (byte) (pNorm.z * 0x80 - 0.5);
                if (pnx != nx || pny != ny || pnz != nz) tFlags |= 0x01;

                tid = tmplPosList.size();
                tmplMap.put(tkey, tid);
                tmplPosList.add(lpos);
                tmplUvList.add(uvCopy);
                tmplNrmList.add(new byte[]{nx, ny, nz});
                tmplMatList.add(mat);
                tmplFlagsList.add(tFlags);
            }

            int cidx = getOrAddPaletteColor(
                    quads.color[qn] & 0xFF,
                    quads.color[qn + 1] & 0xFF,
                    quads.color[qn + 2] & 0xFF,
                    compactLC, palette, paletteMap
            );
            int sl = quads.sunlight[q] & 0x0F;
            int bl = quads.blocklight[q] & 0x0F;
            int lightByte = compactLC ? (((sl >> 1) << 4) | (bl >> 1)) : ((sl << 4) | bl);

            long key = packVoxelKey(bx, by, bz);
            VoxelBucket vb = voxelMap.get(key);
            if (vb == null) {
                vb = new VoxelBucket(bx, by, bz);
                voxelMap.put(key, vb);
            }
            if (isOcc) vb.occluder = true;
            int qa = q * 4;
            vb.addEsc(new EscInstance(tid, lightByte, cidx,
                    quads.ao[qa], quads.ao[qa + 1], quads.ao[qa + 2], quads.ao[qa + 3]));
            totalEsc++;
        }

        if (totalEsc == 0) {
            canQuantTmpl = false;
        }

        // Sort occupied voxels in (bz, bx, by) column order!
        List<VoxelBucket> voxels = new ArrayList<>(voxelMap.values());
        voxels.sort(Comparator
                .comparingInt((VoxelBucket v) -> v.bz)
                .thenComparingInt(v -> v.bx)
                .thenComparingInt(v -> v.by));

        // Build per-tile folded sig_dict & voxel streams
        Map<SigKey, Integer> sigMap = new HashMap<>();
        List<SigKey> sigList = new ArrayList<>();

        ByteArrayOutputStream colCoordsOut = new ByteArrayOutputStream(voxels.size() * 4);
        ByteArrayOutputStream sigIdsOut = new ByteArrayOutputStream(voxels.size() * 2);
        byte[] lightBuf = new byte[totalCa + totalEsc];
        ByteArrayOutputStream tintOut = new ByteArrayOutputStream((totalCa + totalEsc) / 4);
        byte[] caAoBuf = clientAo ? null : new byte[totalCa];
        byte[] escAoBuf = clientAo ? null : new byte[totalEsc * 4];

        int pz = 0, px = 0, py = 0;
        boolean hasPrevXz = false;
        int li = 0, cai = 0, eai = 0;

        for (VoxelBucket vb : voxels) {
            if (!hasPrevXz || vb.bx != px || vb.bz != pz) {
                writeSVarint(colCoordsOut, vb.bz - pz);
                writeSVarint(colCoordsOut, vb.bx - px);
                writeSVarint(colCoordsOut, vb.by - py);
                pz = vb.bz;
                px = vb.bx;
                py = vb.by;
                hasPrevXz = true;
            } else {
                writeSVarint(colCoordsOut, 0);
                writeSVarint(colCoordsOut, 0);
                writeSVarint(colCoordsOut, vb.by - py);
                py = vb.by;
            }

            // Canonicalize intra-voxel ordering so identical voxels always share 1 sigId
            int caLen = vb.ca != null ? vb.ca.size() : 0;
            int escLen = vb.esc != null ? vb.esc.size() : 0;
            if (caLen > 1) {
                vb.ca.sort(Comparator
                        .comparingInt((ClassAQuad c) -> c.dirAndFlags)
                        .thenComparingInt(c -> c.mat)
                        .thenComparingInt(c -> c.colorIdx != 0 ? 1 : 0));
            }
            if (escLen > 1) {
                vb.esc.sort(Comparator
                        .comparingInt((EscInstance e) -> e.tid)
                        .thenComparingInt(e -> e.colorIdx != 0 ? 1 : 0));
            }

            int[] caSig = new int[caLen * 2];
            for (int i = 0; i < caLen; i++) {
                ClassAQuad c = vb.ca.get(i);
                int hasTint = (c.colorIdx != 0) ? 1 : 0;
                caSig[i * 2] = c.dirAndFlags;
                caSig[i * 2 + 1] = (c.mat << 1) | hasTint;
                lightBuf[li++] = (byte) c.lightByte;
                if (hasTint != 0) tintOut.write(c.colorIdx & 0xFF);
                if (!clientAo) caAoBuf[cai++] = (byte) c.aoByte;
            }

            int[] escSig = new int[escLen];
            for (int i = 0; i < escLen; i++) {
                EscInstance e = vb.esc.get(i);
                int hasTint = (e.colorIdx != 0) ? 1 : 0;
                escSig[i] = (e.tid << 1) | hasTint;
                lightBuf[li++] = (byte) e.lightByte;
                if (hasTint != 0) tintOut.write(e.colorIdx & 0xFF);
                if (!clientAo) {
                    escAoBuf[eai * 4] = e.ao0;
                    escAoBuf[eai * 4 + 1] = e.ao1;
                    escAoBuf[eai * 4 + 2] = e.ao2;
                    escAoBuf[eai * 4 + 3] = e.ao3;
                    eai++;
                }
            }

            SigKey sk = new SigKey(vb.occluder, caSig, escSig);
            Integer sid = sigMap.get(sk);
            if (sid == null) {
                sid = sigList.size();
                sigMap.put(sk, sid);
                sigList.add(sk);
            }
            writeUVarint(sigIdsOut, sid);
        }

        int modeFlags = 0;
        if (clientAo) modeFlags |= MODE_CLIENT_AO;
        if (compactLC) modeFlags |= MODE_COMPACT_LIGHT_COLOR;
        if (canQuantTmpl) modeFlags |= MODE_COMPACT_TEMPLATES;

        int totalQuads = totalCa + totalEsc;

        // --- Header (16 bytes) ---
        out.write(FORMAT_VERSION);
        out.write(modeFlags);
        write2byteValue(palette.size());
        write4byteValue(totalQuads);
        write4byteValue(voxels.size());
        write4byteValue(sigList.size());

        // --- Palette ---
        if (palette.size() > 1) {
            byte[] palBuf = new byte[(palette.size() - 1) * 3];
            for (int i = 1; i < palette.size(); i++) {
                int rgb = palette.get(i);
                int o = (i - 1) * 3;
                palBuf[o] = (byte) ((rgb >> 16) & 0xFF);
                palBuf[o + 1] = (byte) ((rgb >> 8) & 0xFF);
                palBuf[o + 2] = (byte) (rgb & 0xFF);
            }
            out.write(palBuf);
        }

        // --- Escape Templates ---
        int tmplCount = tmplPosList.size();
        write4byteValue(tmplCount);
        if (tmplCount > 0) {
            byte[] tFlagsArr = new byte[tmplCount];
            byte[] tMatArr = new byte[tmplCount * 4];
            ByteArrayOutputStream expNrmOut = new ByteArrayOutputStream(tmplCount * 3);
            int expNrmCount = 0;
            for (int t = 0; t < tmplCount; t++) {
                int tf = tmplFlagsList.get(t);
                tFlagsArr[t] = (byte) tf;
                putIntLE(tMatArr, t * 4, tmplMatList.get(t));
                if ((tf & 0x01) != 0) {
                    byte[] ln = tmplNrmList.get(t);
                    expNrmOut.write(ln[0]);
                    expNrmOut.write(ln[1]);
                    expNrmOut.write(ln[2]);
                    expNrmCount++;
                }
            }
            out.write(tFlagsArr);
            out.write(tMatArr);

            if (canQuantTmpl) {
                byte[] tPosQ = new byte[tmplCount * 24];
                byte[] tUvQ = new byte[tmplCount * 16];
                for (int t = 0; t < tmplCount; t++) {
                    float[] lp = tmplPosList.get(t);
                    int po = t * 24;
                    for (int k = 0; k < 12; k++) putShortLE(tPosQ, po + k * 2, Math.round(lp[k] * 256f));
                    float[] lu = tmplUvList.get(t);
                    int uo = t * 16;
                    for (int k = 0; k < 8; k++) putShortLE(tUvQ, uo + k * 2, Math.round(lu[k] * 4096f));
                }
                out.write(tPosQ);
                out.write(tUvQ);
            } else {
                byte[] tPosF = new byte[tmplCount * 48];
                byte[] tUvF = new byte[tmplCount * 32];
                for (int t = 0; t < tmplCount; t++) {
                    float[] lp = tmplPosList.get(t);
                    int po = t * 48;
                    for (int k = 0; k < 12; k++) putIntLE(tPosF, po + k * 4, Float.floatToRawIntBits(lp[k]));
                    float[] lu = tmplUvList.get(t);
                    int uo = t * 32;
                    for (int k = 0; k < 8; k++) putIntLE(tUvF, uo + k * 4, Float.floatToRawIntBits(lu[k]));
                }
                out.write(tPosF);
                out.write(tUvF);
            }

            write4byteValue(expNrmCount);
            if (expNrmCount > 0) {
                out.write(expNrmOut.toByteArray());
            }
        }

        // --- sig_dict ---
        ByteArrayOutputStream sigDictOut = new ByteArrayOutputStream(sigList.size() * 8);
        for (SigKey sk : sigList) {
            int caLen = sk.caSig.length / 2;
            int escLen = sk.escSig.length;
            int hdr = Math.min(caLen, 15);
            if (escLen > 0) hdr |= 0x10;
            if (sk.occluder) hdr |= 0x20;
            sigDictOut.write(hdr);
            if (caLen >= 15) writeUVarint(sigDictOut, caLen);
            if (escLen > 0) writeUVarint(sigDictOut, escLen);
            for (int i = 0; i < caLen; i++) {
                sigDictOut.write(sk.caSig[i * 2] & 0xFF);
                writeUVarint(sigDictOut, sk.caSig[i * 2 + 1]);
            }
            for (int i = 0; i < escLen; i++) {
                writeUVarint(sigDictOut, sk.escSig[i]);
            }
        }
        byte[] sigDictBytes = sigDictOut.toByteArray();
        write4byteValue(sigDictBytes.length);
        out.write(sigDictBytes);

        // --- Voxel streams ---
        byte[] colCoordsBytes = colCoordsOut.toByteArray();
        write4byteValue(colCoordsBytes.length);
        out.write(colCoordsBytes);

        byte[] sigIdsBytes = sigIdsOut.toByteArray();
        write4byteValue(sigIdsBytes.length);
        out.write(sigIdsBytes);

        out.write(lightBuf);

        byte[] tintBytes = tintOut.toByteArray();
        write4byteValue(tintBytes.length);
        out.write(tintBytes);

        if (!clientAo) {
            write4byteValue(totalCa);
            out.write(caAoBuf);
            write4byteValue(totalEsc);
            out.write(escAoBuf);
        }
    }

    private static long packVoxelKey(int bx, int by, int bz) {
        return ((long) (bx & 0x1FFFFF))
                | (((long) (bz & 0x1FFFFF)) << 21)
                | (((long) (by & 0x3FFFFF)) << 42);
    }

    private static int getOrAddPaletteColor(int r, int g, int b, boolean compactLC,
                                            List<Integer> palette, Map<Integer, Integer> paletteMap) {
        if (compactLC) {
            r &= 0xFC;
            g &= 0xFC;
            b &= 0xFC;
            if (r == 0xFC && g == 0xFC && b == 0xFC) return 0;
        }
        int rgb = (r << 16) | (g << 8) | b;
        Integer idx = paletteMap.get(rgb);
        if (idx != null) return idx;
        if (palette.size() < 256) {
            idx = palette.size();
            palette.add(rgb);
            paletteMap.put(rgb, idx);
            return idx;
        }
        // Fallback: closest palette entry (only triggered if a tile has >255 distinct tints)
        int best = 0;
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < palette.size(); i++) {
            int p = palette.get(i);
            int dr = r - ((p >> 16) & 0xFF);
            int dg = g - ((p >> 8) & 0xFF);
            int db = b - (p & 0xFF);
            int d = dr * dr + dg * dg + db * db;
            if (d < bestDist) {
                bestDist = d;
                best = i;
            }
        }
        return best;
    }

    private static final class VoxelBucket {
        final int bx, by, bz;
        boolean occluder;
        List<ClassAQuad> ca;
        List<EscInstance> esc;

        VoxelBucket(int bx, int by, int bz) {
            this.bx = bx;
            this.by = by;
            this.bz = bz;
        }

        void addCa(ClassAQuad q) {
            if (ca == null) ca = new ArrayList<>(4);
            ca.add(q);
        }

        void addEsc(EscInstance e) {
            if (esc == null) esc = new ArrayList<>(2);
            esc.add(e);
        }
    }

    private static final class EscInstance {
        final int tid;
        final int lightByte;
        final int colorIdx;
        final byte ao0, ao1, ao2, ao3;

        EscInstance(int tid, int lightByte, int colorIdx, byte ao0, byte ao1, byte ao2, byte ao3) {
            this.tid = tid;
            this.lightByte = lightByte;
            this.colorIdx = colorIdx;
            this.ao0 = ao0;
            this.ao1 = ao1;
            this.ao2 = ao2;
            this.ao3 = ao3;
        }
    }

    private static final class SigKey {
        final boolean occluder;
        final int[] caSig;
        final int[] escSig;
        final int hash;

        SigKey(boolean occluder, int[] caSig, int[] escSig) {
            this.occluder = occluder;
            this.caSig = caSig;
            this.escSig = escSig;
            int h = occluder ? 1 : 0;
            h = 31 * h + Arrays.hashCode(caSig);
            h = 31 * h + Arrays.hashCode(escSig);
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SigKey that)) return false;
            return hash == that.hash && occluder == that.occluder &&
                    Arrays.equals(caSig, that.caSig) &&
                    Arrays.equals(escSig, that.escSig);
        }
    }

    private static final class TemplateKey {
        final int mat;
        final int tFlags;
        final byte nx, ny, nz;
        final int[] posBits;
        final int[] uvBits;
        final int hash;

        TemplateKey(int mat, int tFlags, byte nx, byte ny, byte nz, int[] posBits, int[] uvBits) {
            this.mat = mat;
            this.tFlags = tFlags;
            this.nx = nx;
            this.ny = ny;
            this.nz = nz;
            this.posBits = posBits;
            this.uvBits = uvBits;
            int h = mat;
            h = 31 * h + tFlags;
            h = 31 * h + nx;
            h = 31 * h + ny;
            h = 31 * h + nz;
            h = 31 * h + Arrays.hashCode(posBits);
            h = 31 * h + Arrays.hashCode(uvBits);
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TemplateKey that)) return false;
            return hash == that.hash && mat == that.mat && tFlags == that.tFlags &&
                    nx == that.nx && ny == that.ny && nz == that.nz &&
                    Arrays.equals(posBits, that.posBits) &&
                    Arrays.equals(uvBits, that.uvBits);
        }
    }

    @Override
    public void close() throws IOException {
        out.close();
    }

    private static final class ClassAQuad {
        final int bx, by, bz;
        final int dirAndFlags; // bits 0..2: dir, 3..5: uvId, 6: diagFlip, 7: randYRot4
        final int mat;
        final int aoByte;
        final int lightByte;
        final int colorIdx;
        final boolean occluder;

        ClassAQuad(int bx, int by, int bz, int dirAndFlags, int mat,
                   int aoByte, int lightByte, int colorIdx, boolean occluder) {
            this.bx = bx;
            this.by = by;
            this.bz = bz;
            this.dirAndFlags = dirAndFlags;
            this.mat = mat;
            this.aoByte = aoByte;
            this.lightByte = lightByte;
            this.colorIdx = colorIdx;
            this.occluder = occluder;
        }
    }

    private static ClassAQuad tryClassifyClassA(QuadData quads, int q, int anchorX, int anchorZ,
                                                List<Integer> palette, Map<Integer, Integer> paletteMap,
                                                boolean compactLC) {
        int qp = q * 12;
        if (quads.position[qp + 6] == quads.position[qp + 9] &&
                quads.position[qp + 7] == quads.position[qp + 10] &&
                quads.position[qp + 8] == quads.position[qp + 11]) {
            return null;
        }

        int sl = quads.sunlight[q] & 0xFF;
        int bl = quads.blocklight[q] & 0xFF;
        if (sl > 15 || bl > 15) return null;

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

        int[][] baseCorners = DIR_CORNERS[dir];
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

        for (int k = 0; k < 4; k++) {
            int expectedU = baseCorners[(startShift + k) & 3][0];
            int expectedV = baseCorners[(startShift + k) & 3][1];
            float actualU = quads.position[qp + k * 3 + au] - uMin;
            float actualV = quads.position[qp + k * 3 + av] - vMin;
            if (Math.abs(actualU - expectedU) > 1e-4f || Math.abs(actualV - expectedV) > 1e-4f) {
                return null;
            }
        }

        // A1: In compact/clientAO mode, canonicalize diagFlip=0 (JS picks brighter AO diagonal).
        int diagFlip = compactLC ? 0 : (startShift & 1);
        int emitOffset = compactLC ? startShift : ((startShift - diagFlip) & 3);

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

        // Owning voxel coordinates (bx, by, bz)
        int[] cell = new int[3];
        cell[ac] = ((dir & 1) == 0) ? (plane - 1) : plane;
        cell[au] = u0;
        cell[av] = v0;
        int bx = cell[0], by = cell[1], bz = cell[2];

        // A2: Unbake VariantSet equal-weight pure Y-rot on +Y/-Y faces
        int randYRot4Bit = 0;
        if (compactLC && quads.randomYRot4[q] && (dir == 2 || dir == 3)) {
            int rot = VariantSet.yRotStep(anchorX + bx, by, anchorZ + bz);
            int uvRot = (dir == 2) ? ((uvId - rot) & 3) : ((uvId + rot) & 3);
            uvId = (uvId & 4) | uvRot;
            randYRot4Bit = 1;
        }

        int dirAndFlags = (dir & 0x07) | ((uvId & 0x07) << 3) | ((diagFlip & 0x01) << 6) | (randYRot4Bit << 7);

        int cidx = getOrAddPaletteColor(
                quads.color[qn] & 0xFF,
                quads.color[qn + 1] & 0xFF,
                quads.color[qn + 2] & 0xFF,
                compactLC, palette, paletteMap
        );

        int qSl = compactLC ? ((sl & 0x0F) >> 1) : (sl & 0x0F);
        int qBl = compactLC ? ((bl & 0x0F) >> 1) : (bl & 0x0F);
        int lightByte = (qSl << 4) | qBl;
        return new ClassAQuad(bx, by, bz, dirAndFlags, quads.materialIndex[q], aoByte, lightByte, cidx, quads.occluder[q]);
    }

    private static int matchAxisDir(byte nx, byte ny, byte nz) {
        if (ny == 0 && nz == 0) {
            if (nx == 127) return 0;
            if (nx == -127 || nx == -128) return 1;
        }
        if (nx == 0 && nz == 0) {
            if (ny == 127) return 2;
            if (ny == -127 || ny == -128) return 3;
        }
        if (nx == 0 && ny == 0) {
            if (nz == 127) return 4;
            if (nz == -127 || nz == -128) return 5;
        }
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

    // --- L1 quad pairing ---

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
        final boolean[] occluder;
        final boolean[] randomYRot4;

        QuadData(int quadCount, float[] position, byte[] normal, byte[] color,
                 float[] uv, byte[] ao, byte[] blocklight, byte[] sunlight, int[] materialIndex,
                 boolean[] occluder, boolean[] randomYRot4) {
            this.quadCount = quadCount;
            this.position = position;
            this.normal = normal;
            this.color = color;
            this.uv = uv;
            this.ao = ao;
            this.blocklight = blocklight;
            this.sunlight = sunlight;
            this.materialIndex = materialIndex;
            this.occluder = occluder;
            this.randomYRot4 = randomYRot4;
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
        boolean[] occ = model.occluder;
        boolean[] ry4 = model.randomYRot4;

        float[] qPos = new float[faceCount * 12];
        byte[] qNrm = new byte[faceCount * 3];
        byte[] qCol = new byte[faceCount * 3];
        float[] qUv = new float[faceCount * 8];
        byte[] qAo = new byte[faceCount * 4];
        byte[] qBl = new byte[faceCount];
        byte[] qSl = new byte[faceCount];
        int[] qMat = new int[faceCount];
        boolean[] qOcc = new boolean[faceCount];
        boolean[] qRy4 = new boolean[faceCount];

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

            if (t + 1 < faceCount && canPairAttributes(t, t + 1, mat, col, bl, sl, occ)) {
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
            qNrm[qn] = (byte) (nA.x * 0x80 - 0.5);
            qNrm[qn + 1] = (byte) (nA.y * 0x80 - 0.5);
            qNrm[qn + 2] = (byte) (nA.z * 0x80 - 0.5);
            qCol[qn] = (byte) (int) (col[ci] * 0xFF);
            qCol[qn + 1] = (byte) (int) (col[ci + 1] * 0xFF);
            qCol[qn + 2] = (byte) (int) (col[ci + 2] * 0xFF);
            qBl[q] = bl[t * ArrayTileModel.FI_BLOCKLIGHT];
            qSl[q] = sl[t * ArrayTileModel.FI_SUNLIGHT];
            qMat[q] = mat[t * ArrayTileModel.FI_MATERIAL_INDEX];
            qOcc[q] = (occ != null && occ[t]);
            qRy4[q] = (ry4 != null && ry4[t]);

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
                copyVertex(t * 3, pos, uv, ao, qp, qu, qa, qPos, qUv, qAo);
                copyVertex(t * 3 + 1, pos, uv, ao, qp + 3, qu + 2, qa + 1, qPos, qUv, qAo);
                copyVertex(t * 3 + 2, pos, uv, ao, qp + 6, qu + 4, qa + 2, qPos, qUv, qAo);
                copyVertex(t * 3 + 2, pos, uv, ao, qp + 9, qu + 6, qa + 3, qPos, qUv, qAo);
                t += 1;
            }
            q++;
        }

        return new QuadData(q, qPos, qNrm, qCol, qUv, qAo, qBl, qSl, qMat, qOcc, qRy4);
    }

    private static boolean canPairAttributes(int a, int b, int[] mat, float[] col, byte[] bl, byte[] sl, boolean[] occ) {
        if (mat[a * ArrayTileModel.FI_MATERIAL_INDEX] != mat[b * ArrayTileModel.FI_MATERIAL_INDEX]) return false;
        if (bl[a * ArrayTileModel.FI_BLOCKLIGHT] != bl[b * ArrayTileModel.FI_BLOCKLIGHT]) return false;
        if (sl[a * ArrayTileModel.FI_SUNLIGHT] != sl[b * ArrayTileModel.FI_SUNLIGHT]) return false;
        if (occ != null && occ[a] != occ[b]) return false;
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
                    return new int[]{tA, tB, i, (i + 1) % 3, i2, (j + 2) % 3};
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
        qPos[dp] = pos[sp];
        qPos[dp + 1] = pos[sp + 1];
        qPos[dp + 2] = pos[sp + 2];
        int su = srcV * 2;
        qUv[du] = uv[su];
        qUv[du + 1] = uv[su + 1];
        qAo[da] = (byte) (int) (ao[srcV] * 0xFF);
    }

    private static void writeUVarint(ByteArrayOutputStream dst, int n) {
        int v = n;
        while ((v & ~0x7F) != 0) {
            dst.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        dst.write(v);
    }

    private static void writeSVarint(ByteArrayOutputStream dst, int n) {
        writeUVarint(dst, (n << 1) ^ (n >> 31));
    }

    private static void putShortLE(byte[] buf, int o, int v) {
        buf[o] = (byte) (v & 0xFF);
        buf[o + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static void putIntLE(byte[] buf, int o, int v) {
        buf[o] = (byte) (v & 0xFF);
        buf[o + 1] = (byte) ((v >> 8) & 0xFF);
        buf[o + 2] = (byte) ((v >> 16) & 0xFF);
        buf[o + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private void write2byteValue(int value) throws IOException {
        if (value > 0xFFFF) throw new IOException("Value too high: " + value);
        out.write(value & 0xFF);
        out.write((value >> 8) & 0xFF);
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
        p2x -= p1x;
        p2y -= p1y;
        p2z -= p1z;
        p3x -= p1x;
        p3y -= p1y;
        p3z -= p1z;

        target.x = p2y * p3z - p2z * p3y;
        target.y = p2z * p3x - p2x * p3z;
        target.z = p2x * p3y - p2y * p3x;

        target.normalize();
    }

}
