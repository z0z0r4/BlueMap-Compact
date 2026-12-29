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
import de.bluecolored.bluemap.core.util.MergeSort;
import de.bluecolored.bluemap.core.util.math.VectorM3f;
import de.bluecolored.bluemap.core.util.stream.CountingOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

@SuppressWarnings("unused")
public class BMTWriter implements Closeable {

    // BMT v1 (self-contained per tile, Voxel-Column + Folded sig_dict + 1-block border halo AO):
    //   - Header (19 bytes):
    //       4B magic 'B','M','T',0x01, u8 modeFlags, u16 palCount (LE),
    //       u32 totalQuads (LE), u32 voxelCount (LE), u32 sigCount (LE)
    //     modeFlags:
    //       0x01: clientAO (omit AO stream, JS reconstructs from exact Java occluder bit + halo)
    //       0x02: compactLC (3-bit light + 6-bit tint + A1 diag canonicalization)
    //       0x04: compactTmpl (i16 1/256 pos + i16 1/4096 uv; 0 = f32 lossless)
    //   - Tail: u32 haloCount (LE) + haloCoordsLen (u32 LE) + sorted (dz, dx, dy) svarint deltas.
    //   - Primitive open-addressed hash tables & flat arrays eliminate per-quad/per-voxel GC churn.
    public static final byte MAGIC_0 = 'B';
    public static final byte MAGIC_1 = 'M';
    public static final byte MAGIC_2 = 'T';
    public static final byte FORMAT_VERSION = 1;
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

    // Primitive palette (max 256 entries, index 0 = implicit white 0xFFFFFF)
    private final int[] palRgb = new int[256];
    private final int[] palBuckets = new int[512];
    private int palSize;

    // Primitive Escape template table
    private int tmplCap, tmplCount;
    private float[] tPosF, tUvF;
    private int[] tPosKey, tUvKey, tMat;
    private byte[] tNrm, tFlags;
    private int[] tmplBuckets;
    private final int[] scratchPosKey = new int[12];
    private final int[] scratchUvKey = new int[8];
    private final float[] scratchPosF = new float[12];

    // Primitive voxel hash table (open-addressed, singly-linked quad lists)
    private int vCap, vCount;
    private int[] vHashBuckets;
    private long[] vKeys;
    private int[] vBx, vBy, vBz, vHead;
    private byte[] vOcc;

    // Primitive sig_dict table
    private int sigCap, sigCount, sigPoolSize;
    private int[] sigBuckets;
    private int[] sigPool;
    private int[] sigPoolOff, sigCaLen, sigEscLen, sigHash;
    private byte[] sigOcc;

    public BMTWriter(OutputStream out) {
        this(out, true);
    }

    public BMTWriter(OutputStream out, boolean clientAo) {
        this.out = new CountingOutputStream(out);
        this.clientAo = clientAo;
    }

    public void write(ArrayTileModel model) throws IOException {
        write(model, 0, 0, null, null, null, 0);
    }

    public void write(ArrayTileModel model, int anchorX, int anchorZ) throws IOException {
        write(model, anchorX, anchorZ, null, null, null, 0);
    }

    public void write(ArrayTileModel model, int anchorX, int anchorZ,
                      int[] haloLx, int[] haloLy, int[] haloLz, int haloCount) throws IOException {
        QuadData quads = buildQuads(model);
        boolean compactLC = clientAo;
        int quadCount = quads.quadCount;

        // Init primitive palette
        palSize = 1;
        palRgb[0] = 0xFFFFFF;
        Arrays.fill(palBuckets, -1);
        palBuckets[mixInt(0xFFFFFF) & 511] = 0;

        // Init primitive voxel table
        int initVCap = nextPow2(Math.max(16, quadCount / 2 + 8));
        vCap = initVCap;
        vCount = 0;
        vHashBuckets = new int[vCap * 2];
        Arrays.fill(vHashBuckets, -1);
        vKeys = new long[vCap];
        vBx = new int[vCap];
        vBy = new int[vCap];
        vBz = new int[vCap];
        vHead = new int[vCap];
        vOcc = new byte[vCap];

        // Init primitive template table
        tmplCap = 64;
        tmplCount = 0;
        tPosF = new float[tmplCap * 12];
        tUvF = new float[tmplCap * 8];
        tPosKey = new int[tmplCap * 12];
        tUvKey = new int[tmplCap * 8];
        tMat = new int[tmplCap];
        tNrm = new byte[tmplCap * 3];
        tFlags = new byte[tmplCap];
        tmplBuckets = new int[tmplCap * 2];
        Arrays.fill(tmplBuckets, -1);

        // Per-quad primitive arrays (0 heap objects per quad!)
        int[] qNext = new int[quadCount];
        int[] qMatOrTid = new int[quadCount];
        int[] qFlag = new int[quadCount]; // >= 0: Class A dirAndFlags; -1: Escape
        int[] qColorIdx = new int[quadCount];
        byte[] qLight = new byte[quadCount];
        byte[] qAoByte = clientAo ? null : new byte[quadCount];

        int[] tmpAo = new int[1];
        int[] tmpMappedUv = new int[8];
        VectorM3f pNorm = new VectorM3f(0, 0, 0);
        boolean canQuantTmpl = compactLC;
        int totalCa = 0;
        int totalEsc = 0;

        for (int q = 0; q < quadCount; q++) {
            int caDF = tryClassifyClassA(quads, q, anchorX, anchorZ, compactLC, tmpMappedUv, tmpAo, pNorm);
            if (caDF >= 0) {
                // pNorm repurposed? No, use tmpMappedUv[0..2] for (bx, by, bz)
                int bx = tmpMappedUv[0], by = tmpMappedUv[1], bz = tmpMappedUv[2];
                int qn = q * 3;
                int cidx = getOrAddPaletteColor(
                        quads.color[qn] & 0xFF,
                        quads.color[qn + 1] & 0xFF,
                        quads.color[qn + 2] & 0xFF,
                        compactLC
                );
                int sl = quads.sunlight[q] & 0x0F;
                int bl = quads.blocklight[q] & 0x0F;
                int qSl = compactLC ? (sl >> 1) : sl;
                int qBl = compactLC ? (bl >> 1) : bl;

                qMatOrTid[q] = quads.materialIndex[q];
                qFlag[q] = caDF;
                qColorIdx[q] = cidx;
                qLight[q] = (byte) ((qSl << 4) | qBl);
                if (!clientAo) qAoByte[q] = (byte) tmpAo[0];

                int vIdx = findOrAddVoxel(bx, by, bz);
                if (quads.occluder[q]) vOcc[vIdx] = 1;
                qNext[q] = vHead[vIdx];
                vHead[vIdx] = q;
                totalCa++;
                continue;
            }

            // Escape quad -> deduplicated local template (0 allocations!)
            int qp = q * 12;
            int qu = q * 8;
            int qn = q * 3;
            float cx = (quads.position[qp] + quads.position[qp + 3] + quads.position[qp + 6] + quads.position[qp + 9]) * 0.25f;
            float cy = (quads.position[qp + 1] + quads.position[qp + 4] + quads.position[qp + 7] + quads.position[qp + 10]) * 0.25f;
            float cz = (quads.position[qp + 2] + quads.position[qp + 5] + quads.position[qp + 8] + quads.position[qp + 11]) * 0.25f;
            int bx = (int) Math.floor(cx);
            int by = (int) Math.floor(cy);
            int bz = (int) Math.floor(cz);

            float posScale = compactLC ? 256f : 10000f;
            for (int v = 0; v < 4; v++) {
                int o = v * 3;
                float lx = quads.position[qp + o] - bx;
                float ly = quads.position[qp + o + 1] - by;
                float lz = quads.position[qp + o + 2] - bz;
                scratchPosF[o] = lx;
                scratchPosF[o + 1] = ly;
                scratchPosF[o + 2] = lz;
                scratchPosKey[o] = Math.round(lx * posScale);
                scratchPosKey[o + 1] = Math.round(ly * posScale);
                scratchPosKey[o + 2] = Math.round(lz * posScale);
                if (canQuantTmpl && (Math.abs(lx) > 127.0f || Math.abs(ly) > 127.0f || Math.abs(lz) > 127.0f)) {
                    canQuantTmpl = false;
                }
            }
            for (int k = 0; k < 8; k++) {
                float fv = quads.uv[qu + k];
                scratchUvKey[k] = compactLC ? Math.round(fv * 4096f) : Float.floatToRawIntBits(fv);
                if (canQuantTmpl && Math.abs(fv) > 7.99f) {
                    canQuantTmpl = false;
                }
            }

            int mat = quads.materialIndex[q];
            byte nx = quads.normal[qn], ny = quads.normal[qn + 1], nz = quads.normal[qn + 2];
            boolean isOcc = quads.occluder[q];
            boolean isRandOff = ((quads.sunlight[q] & 0x10) != 0);
            int tf = (isOcc ? 0x02 : 0) | (isRandOff ? 0x04 : 0);

            int tid = findOrAddTemplate(mat, tf, nx, ny, nz, scratchPosF, quads.uv, qu, scratchPosKey, scratchUvKey, pNorm);

            int cidx = getOrAddPaletteColor(
                    quads.color[qn] & 0xFF,
                    quads.color[qn + 1] & 0xFF,
                    quads.color[qn + 2] & 0xFF,
                    compactLC
            );
            int sl = quads.sunlight[q] & 0x0F;
            int bl = quads.blocklight[q] & 0x0F;
            qMatOrTid[q] = tid;
            qFlag[q] = -1;
            qColorIdx[q] = cidx;
            qLight[q] = (byte) (compactLC ? (((sl >> 1) << 4) | (bl >> 1)) : ((sl << 4) | bl));

            int vIdx = findOrAddVoxel(bx, by, bz);
            if (isOcc) vOcc[vIdx] = 1;
            qNext[q] = vHead[vIdx];
            vHead[vIdx] = q;
            totalEsc++;
        }

        if (totalEsc == 0) {
            canQuantTmpl = false;
        }

        // Sort occupied voxel indices in (bz, bx, by) column order using primitive MergeSort
        int[] vOrder = new int[vCount];
        int[] vOrderSupport = new int[vCount];
        for (int i = 0; i < vCount; i++) {
            vOrder[i] = i;
            vOrderSupport[i] = i;
        }
        if (vCount > 1) {
            MergeSort.mergeSortInt(vOrder, 0, vCount, this::compareVoxels, vOrderSupport);
        }

        // Init primitive sig_dict
        sigCap = Math.max(64, Math.min(vCount, 512));
        sigCap = nextPow2(sigCap);
        sigCount = 0;
        sigPoolSize = 0;
        sigBuckets = new int[sigCap * 2];
        Arrays.fill(sigBuckets, -1);
        sigPool = new int[sigCap * 8];
        sigPoolOff = new int[sigCap];
        sigCaLen = new int[sigCap];
        sigEscLen = new int[sigCap];
        sigHash = new int[sigCap];
        sigOcc = new byte[sigCap];

        // Reusable per-voxel scratch buffers
        int[] caQScr = new int[32];
        int[] caDfScr = new int[32];
        int[] caMatTScr = new int[32];
        int[] escQScr = new int[32];
        int[] escTidTScr = new int[32];

        ByteArrayOutputStream colCoordsOut = new ByteArrayOutputStream(vCount * 4);
        ByteArrayOutputStream sigIdsOut = new ByteArrayOutputStream(vCount * 2);
        byte[] lightBuf = new byte[totalCa + totalEsc];
        ByteArrayOutputStream tintOut = new ByteArrayOutputStream((totalCa + totalEsc) / 4);
        byte[] caAoBuf = clientAo ? null : new byte[totalCa];
        byte[] escAoBuf = clientAo ? null : new byte[totalEsc * 4];

        int pz = 0, px = 0, py = 0;
        boolean hasPrevXz = false;
        int li = 0, cai = 0, eai = 0;

        for (int oi = 0; oi < vCount; oi++) {
            int vi = vOrder[oi];
            int bx = vBx[vi], by = vBy[vi], bz = vBz[vi];
            if (!hasPrevXz || bx != px || bz != pz) {
                writeSVarint(colCoordsOut, bz - pz);
                writeSVarint(colCoordsOut, bx - px);
                writeSVarint(colCoordsOut, by - py);
                pz = bz;
                px = bx;
                py = by;
                hasPrevXz = true;
            } else {
                writeSVarint(colCoordsOut, 0);
                writeSVarint(colCoordsOut, 0);
                writeSVarint(colCoordsOut, by - py);
                py = by;
            }

            // Collect voxel's quads from linked list
            int caLen = 0, escLen = 0;
            for (int q = vHead[vi]; q != -1; q = qNext[q]) {
                int fl = qFlag[q];
                int hasTint = (qColorIdx[q] != 0) ? 1 : 0;
                if (fl >= 0) {
                    if (caLen == caQScr.length) {
                        int nc = caLen * 2;
                        caQScr = Arrays.copyOf(caQScr, nc);
                        caDfScr = Arrays.copyOf(caDfScr, nc);
                        caMatTScr = Arrays.copyOf(caMatTScr, nc);
                    }
                    caQScr[caLen] = q;
                    caDfScr[caLen] = fl;
                    caMatTScr[caLen] = (qMatOrTid[q] << 1) | hasTint;
                    caLen++;
                } else {
                    if (escLen == escQScr.length) {
                        int nc = escLen * 2;
                        escQScr = Arrays.copyOf(escQScr, nc);
                        escTidTScr = Arrays.copyOf(escTidTScr, nc);
                    }
                    escQScr[escLen] = q;
                    escTidTScr[escLen] = (qMatOrTid[q] << 1) | hasTint;
                    escLen++;
                }
            }

            // Canonical insertion sort (tiny n: typically 1..4)
            for (int i = 1; i < caLen; i++) {
                int df = caDfScr[i], mt = caMatTScr[i], qq = caQScr[i];
                int j = i - 1;
                while (j >= 0 && compareCa(caDfScr[j], caMatTScr[j], df, mt) > 0) {
                    caDfScr[j + 1] = caDfScr[j];
                    caMatTScr[j + 1] = caMatTScr[j];
                    caQScr[j + 1] = caQScr[j];
                    j--;
                }
                caDfScr[j + 1] = df;
                caMatTScr[j + 1] = mt;
                caQScr[j + 1] = qq;
            }
            for (int i = 1; i < escLen; i++) {
                int tt = escTidTScr[i], qq = escQScr[i];
                int j = i - 1;
                while (j >= 0 && compareEsc(escTidTScr[j], tt) > 0) {
                    escTidTScr[j + 1] = escTidTScr[j];
                    escQScr[j + 1] = escQScr[j];
                    j--;
                }
                escTidTScr[j + 1] = tt;
                escQScr[j + 1] = qq;
            }

            // Emit per-face / per-instance streams in exact canonical order
            for (int i = 0; i < caLen; i++) {
                int q = caQScr[i];
                lightBuf[li++] = qLight[q];
                int ci = qColorIdx[q];
                if (ci != 0) tintOut.write(ci & 0xFF);
                if (!clientAo) caAoBuf[cai++] = qAoByte[q];
            }
            for (int i = 0; i < escLen; i++) {
                int q = escQScr[i];
                lightBuf[li++] = qLight[q];
                int ci = qColorIdx[q];
                if (ci != 0) tintOut.write(ci & 0xFF);
                if (!clientAo) {
                    int qa = q * 4;
                    escAoBuf[eai * 4] = quads.ao[qa];
                    escAoBuf[eai * 4 + 1] = quads.ao[qa + 1];
                    escAoBuf[eai * 4 + 2] = quads.ao[qa + 2];
                    escAoBuf[eai * 4 + 3] = quads.ao[qa + 3];
                    eai++;
                }
            }

            int sid = findOrAddSig(vOcc[vi], caLen, escLen, caDfScr, caMatTScr, escTidTScr);
            writeUVarint(sigIdsOut, sid);
        }

        int modeFlags = 0;
        if (clientAo) modeFlags |= MODE_CLIENT_AO;
        if (compactLC) modeFlags |= MODE_COMPACT_LIGHT_COLOR;
        if (canQuantTmpl) modeFlags |= MODE_COMPACT_TEMPLATES;

        int totalQuads = totalCa + totalEsc;

        // --- Header (19 bytes: 'B','M','T',0x01 + modeFlags + palCount + totalQuads + voxelCount + sigCount) ---
        out.write(MAGIC_0);
        out.write(MAGIC_1);
        out.write(MAGIC_2);
        out.write(FORMAT_VERSION);
        out.write(modeFlags);
        write2byteValue(palSize);
        write4byteValue(totalQuads);
        write4byteValue(vCount);
        write4byteValue(sigCount);

        // --- Palette ---
        if (palSize > 1) {
            byte[] palBuf = new byte[(palSize - 1) * 3];
            for (int i = 1; i < palSize; i++) {
                int rgb = palRgb[i];
                int o = (i - 1) * 3;
                palBuf[o] = (byte) ((rgb >> 16) & 0xFF);
                palBuf[o + 1] = (byte) ((rgb >> 8) & 0xFF);
                palBuf[o + 2] = (byte) (rgb & 0xFF);
            }
            out.write(palBuf);
        }

        // --- Escape Templates ---
        write4byteValue(tmplCount);
        if (tmplCount > 0) {
            byte[] tMatArr = new byte[tmplCount * 4];
            ByteArrayOutputStream expNrmOut = new ByteArrayOutputStream(tmplCount * 3);
            int expNrmCount = 0;
            for (int t = 0; t < tmplCount; t++) {
                putIntLE(tMatArr, t * 4, tMat[t]);
                if ((tFlags[t] & 0x01) != 0) {
                    int no = t * 3;
                    expNrmOut.write(tNrm[no]);
                    expNrmOut.write(tNrm[no + 1]);
                    expNrmOut.write(tNrm[no + 2]);
                    expNrmCount++;
                }
            }
            out.write(tFlags, 0, tmplCount);
            out.write(tMatArr);

            if (canQuantTmpl) {
                byte[] tPosQ = new byte[tmplCount * 24];
                byte[] tUvQ = new byte[tmplCount * 16];
                for (int t = 0; t < tmplCount; t++) {
                    int pSrc = t * 12, pDst = t * 24;
                    for (int k = 0; k < 12; k++) putShortLE(tPosQ, pDst + k * 2, Math.round(tPosF[pSrc + k] * 256f));
                    int uSrc = t * 8, uDst = t * 16;
                    for (int k = 0; k < 8; k++) putShortLE(tUvQ, uDst + k * 2, Math.round(tUvF[uSrc + k] * 4096f));
                }
                out.write(tPosQ);
                out.write(tUvQ);
            } else {
                byte[] tPosOut = new byte[tmplCount * 48];
                byte[] tUvOut = new byte[tmplCount * 32];
                for (int t = 0; t < tmplCount; t++) {
                    int pSrc = t * 12, pDst = t * 48;
                    for (int k = 0; k < 12; k++) putIntLE(tPosOut, pDst + k * 4, Float.floatToRawIntBits(tPosF[pSrc + k]));
                    int uSrc = t * 8, uDst = t * 32;
                    for (int k = 0; k < 8; k++) putIntLE(tUvOut, uDst + k * 4, Float.floatToRawIntBits(tUvF[uSrc + k]));
                }
                out.write(tPosOut);
                out.write(tUvOut);
            }

            write4byteValue(expNrmCount);
            if (expNrmCount > 0) {
                out.write(expNrmOut.toByteArray());
            }
        }

        // --- sig_dict ---
        ByteArrayOutputStream sigDictOut = new ByteArrayOutputStream(sigCount * 8);
        for (int s = 0; s < sigCount; s++) {
            int caLen = sigCaLen[s];
            int escLen = sigEscLen[s];
            int off = sigPoolOff[s];
            int hdr = Math.min(caLen, 15);
            if (escLen > 0) hdr |= 0x10;
            if (sigOcc[s] != 0) hdr |= 0x20;
            sigDictOut.write(hdr);
            if (caLen >= 15) writeUVarint(sigDictOut, caLen);
            if (escLen > 0) writeUVarint(sigDictOut, escLen);
            for (int i = 0; i < caLen; i++) {
                sigDictOut.write(sigPool[off + i * 2] & 0xFF);
                writeUVarint(sigDictOut, sigPool[off + i * 2 + 1]);
            }
            int eOff = off + caLen * 2;
            for (int i = 0; i < escLen; i++) {
                writeUVarint(sigDictOut, sigPool[eOff + i]);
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

        // --- 1-block outer border halo occluders (sorted by (lz, lx, ly)) ---
        if (haloCount > 0 && haloLx != null && haloLy != null && haloLz != null) {
            int[] hOrder = new int[haloCount];
            int[] hSupp = new int[haloCount];
            for (int i = 0; i < haloCount; i++) {
                hOrder[i] = i;
                hSupp[i] = i;
            }
            if (haloCount > 1) {
                MergeSort.mergeSortInt(hOrder, 0, haloCount, (a, b) -> {
                    int c = Integer.compare(haloLz[a], haloLz[b]);
                    if (c != 0) return c;
                    c = Integer.compare(haloLx[a], haloLx[b]);
                    if (c != 0) return c;
                    return Integer.compare(haloLy[a], haloLy[b]);
                }, hSupp);
            }
            ByteArrayOutputStream hOut = new ByteArrayOutputStream(haloCount * 4);
            int hz = 0, hx = 0, hy = 0;
            boolean hPrev = false;
            for (int i = 0; i < haloCount; i++) {
                int idx = hOrder[i];
                int lx = haloLx[idx], ly = haloLy[idx], lz = haloLz[idx];
                if (!hPrev || lx != hx || lz != hz) {
                    writeSVarint(hOut, lz - hz);
                    writeSVarint(hOut, lx - hx);
                    writeSVarint(hOut, ly - hy);
                    hz = lz;
                    hx = lx;
                    hy = ly;
                    hPrev = true;
                } else {
                    writeSVarint(hOut, 0);
                    writeSVarint(hOut, 0);
                    writeSVarint(hOut, ly - hy);
                    hy = ly;
                }
            }
            byte[] hBytes = hOut.toByteArray();
            write4byteValue(haloCount);
            write4byteValue(hBytes.length);
            out.write(hBytes);
        } else {
            write4byteValue(0);
        }
    }

    private int compareVoxels(int a, int b) {
        int c = Integer.compare(vBz[a], vBz[b]);
        if (c != 0) return c;
        c = Integer.compare(vBx[a], vBx[b]);
        if (c != 0) return c;
        return Integer.compare(vBy[a], vBy[b]);
    }

    private static int compareCa(int df1, int mt1, int df2, int mt2) {
        if (df1 != df2) return Integer.compare(df1, df2);
        int m1 = mt1 >>> 1, m2 = mt2 >>> 1;
        if (m1 != m2) return Integer.compare(m1, m2);
        return Integer.compare(mt1 & 1, mt2 & 1);
    }

    private static int compareEsc(int tt1, int tt2) {
        int t1 = tt1 >>> 1, t2 = tt2 >>> 1;
        if (t1 != t2) return Integer.compare(t1, t2);
        return Integer.compare(tt1 & 1, tt2 & 1);
    }

    // --- Primitive palette ---
    private int getOrAddPaletteColor(int r, int g, int b, boolean compactLC) {
        if (compactLC) {
            r &= 0xFC;
            g &= 0xFC;
            b &= 0xFC;
            if (r == 0xFC && g == 0xFC && b == 0xFC) return 0;
        }
        int rgb = (r << 16) | (g << 8) | b;
        int slot = mixInt(rgb) & 511;
        while (true) {
            int idx = palBuckets[slot];
            if (idx == -1) break;
            if (palRgb[idx] == rgb) return idx;
            slot = (slot + 1) & 511;
        }
        if (palSize < 256) {
            int idx = palSize++;
            palRgb[idx] = rgb;
            palBuckets[slot] = idx;
            return idx;
        }
        int best = 0;
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < palSize; i++) {
            int p = palRgb[i];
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

    // --- Primitive voxel hash table ---
    private int findOrAddVoxel(int bx, int by, int bz) {
        long key = ((long) (bx & 0x1FFFFF))
                | (((long) (bz & 0x1FFFFF)) << 21)
                | (((long) (by & 0x3FFFFF)) << 42);
        int mask = vHashBuckets.length - 1;
        int slot = mixLong(key) & mask;
        while (true) {
            int idx = vHashBuckets[slot];
            if (idx == -1) break;
            if (vKeys[idx] == key) return idx;
            slot = (slot + 1) & mask;
        }
        if (vCount >= vCap) {
            growVoxels();
            mask = vHashBuckets.length - 1;
            slot = mixLong(key) & mask;
            while (vHashBuckets[slot] != -1) slot = (slot + 1) & mask;
        }
        int idx = vCount++;
        vKeys[idx] = key;
        vBx[idx] = bx;
        vBy[idx] = by;
        vBz[idx] = bz;
        vHead[idx] = -1;
        vOcc[idx] = 0;
        vHashBuckets[slot] = idx;
        return idx;
    }

    private void growVoxels() {
        int newCap = vCap * 2;
        vKeys = Arrays.copyOf(vKeys, newCap);
        vBx = Arrays.copyOf(vBx, newCap);
        vBy = Arrays.copyOf(vBy, newCap);
        vBz = Arrays.copyOf(vBz, newCap);
        vHead = Arrays.copyOf(vHead, newCap);
        vOcc = Arrays.copyOf(vOcc, newCap);
        int newMask = newCap * 2 - 1;
        int[] nb = new int[newCap * 2];
        Arrays.fill(nb, -1);
        for (int i = 0; i < vCount; i++) {
            int s = mixLong(vKeys[i]) & newMask;
            while (nb[s] != -1) s = (s + 1) & newMask;
            nb[s] = i;
        }
        vHashBuckets = nb;
        vCap = newCap;
    }

    // --- Primitive template hash table ---
    private int findOrAddTemplate(int mat, int tf, byte nx, byte ny, byte nz,
                                  float[] posF, float[] uvSrc, int uvOff,
                                  int[] posKey, int[] uvKey, VectorM3f pNorm) {
        int h = mat;
        h = 31 * h + tf;
        h = 31 * h + nx;
        h = 31 * h + ny;
        h = 31 * h + nz;
        for (int k = 0; k < 12; k++) h = 31 * h + posKey[k];
        for (int k = 0; k < 8; k++) h = 31 * h + uvKey[k];

        int mask = tmplBuckets.length - 1;
        int slot = mixInt(h) & mask;
        while (true) {
            int t = tmplBuckets[slot];
            if (t == -1) break;
            if (tMat[t] == mat && (tFlags[t] & 0x06) == tf) {
                int no = t * 3;
                if (tNrm[no] == nx && tNrm[no + 1] == ny && tNrm[no + 2] == nz
                        && eqSlice(tPosKey, t * 12, posKey, 12)
                        && eqSlice(tUvKey, t * 8, uvKey, 8)) {
                    return t;
                }
            }
            slot = (slot + 1) & mask;
        }

        if (tmplCount >= tmplCap) {
            growTemplates();
            mask = tmplBuckets.length - 1;
            slot = mixInt(h) & mask;
            while (tmplBuckets[slot] != -1) slot = (slot + 1) & mask;
        }

        calculateSurfaceNormal(
                posF[0], posF[1], posF[2],
                posF[3], posF[4], posF[5],
                posF[6], posF[7], posF[8],
                pNorm
        );
        byte pnx = (byte) (pNorm.x * 0x80 - 0.5);
        byte pny = (byte) (pNorm.y * 0x80 - 0.5);
        byte pnz = (byte) (pNorm.z * 0x80 - 0.5);
        if (pnx != nx || pny != ny || pnz != nz) tf |= 0x01;

        int tid = tmplCount++;
        tMat[tid] = mat;
        tFlags[tid] = (byte) tf;
        int no = tid * 3;
        tNrm[no] = nx;
        tNrm[no + 1] = ny;
        tNrm[no + 2] = nz;
        System.arraycopy(posF, 0, tPosF, tid * 12, 12);
        System.arraycopy(uvSrc, uvOff, tUvF, tid * 8, 8);
        System.arraycopy(posKey, 0, tPosKey, tid * 12, 12);
        System.arraycopy(uvKey, 0, tUvKey, tid * 8, 8);
        tmplBuckets[slot] = tid;
        return tid;
    }

    private void growTemplates() {
        int newCap = tmplCap * 2;
        tPosF = Arrays.copyOf(tPosF, newCap * 12);
        tUvF = Arrays.copyOf(tUvF, newCap * 8);
        tPosKey = Arrays.copyOf(tPosKey, newCap * 12);
        tUvKey = Arrays.copyOf(tUvKey, newCap * 8);
        tMat = Arrays.copyOf(tMat, newCap);
        tNrm = Arrays.copyOf(tNrm, newCap * 3);
        tFlags = Arrays.copyOf(tFlags, newCap);
        int newMask = newCap * 2 - 1;
        int[] nb = new int[newCap * 2];
        Arrays.fill(nb, -1);
        for (int t = 0; t < tmplCount; t++) {
            int h = tMat[t];
            h = 31 * h + (tFlags[t] & 0x06);
            int no = t * 3;
            h = 31 * h + tNrm[no];
            h = 31 * h + tNrm[no + 1];
            h = 31 * h + tNrm[no + 2];
            int po = t * 12;
            for (int k = 0; k < 12; k++) h = 31 * h + tPosKey[po + k];
            int uo = t * 8;
            for (int k = 0; k < 8; k++) h = 31 * h + tUvKey[uo + k];
            int s = mixInt(h) & newMask;
            while (nb[s] != -1) s = (s + 1) & newMask;
            nb[s] = t;
        }
        tmplBuckets = nb;
        tmplCap = newCap;
    }

    // --- Primitive sig_dict hash table ---
    private int findOrAddSig(byte occ, int caLen, int escLen, int[] caDf, int[] caMatT, int[] escTidT) {
        int h = occ;
        h = 31 * h + caLen;
        h = 31 * h + escLen;
        for (int i = 0; i < caLen; i++) {
            h = 31 * h + caDf[i];
            h = 31 * h + caMatT[i];
        }
        for (int i = 0; i < escLen; i++) {
            h = 31 * h + escTidT[i];
        }

        int mask = sigBuckets.length - 1;
        int slot = mixInt(h) & mask;
        while (true) {
            int s = sigBuckets[slot];
            if (s == -1) break;
            if (sigHash[s] == h && sigOcc[s] == occ && sigCaLen[s] == caLen && sigEscLen[s] == escLen) {
                int off = sigPoolOff[s];
                boolean eq = true;
                for (int i = 0; i < caLen; i++) {
                    if (sigPool[off + i * 2] != caDf[i] || sigPool[off + i * 2 + 1] != caMatT[i]) {
                        eq = false;
                        break;
                    }
                }
                if (eq) {
                    int eOff = off + caLen * 2;
                    for (int i = 0; i < escLen; i++) {
                        if (sigPool[eOff + i] != escTidT[i]) {
                            eq = false;
                            break;
                        }
                    }
                }
                if (eq) return s;
            }
            slot = (slot + 1) & mask;
        }

        if (sigCount >= sigCap) {
            growSigs();
            mask = sigBuckets.length - 1;
            slot = mixInt(h) & mask;
            while (sigBuckets[slot] != -1) slot = (slot + 1) & mask;
        }
        int needed = caLen * 2 + escLen;
        if (sigPoolSize + needed > sigPool.length) {
            int newLen = Math.max(sigPool.length * 2, sigPoolSize + needed);
            sigPool = Arrays.copyOf(sigPool, newLen);
        }

        int sid = sigCount++;
        int off = sigPoolSize;
        for (int i = 0; i < caLen; i++) {
            sigPool[sigPoolSize++] = caDf[i];
            sigPool[sigPoolSize++] = caMatT[i];
        }
        for (int i = 0; i < escLen; i++) {
            sigPool[sigPoolSize++] = escTidT[i];
        }
        sigPoolOff[sid] = off;
        sigCaLen[sid] = caLen;
        sigEscLen[sid] = escLen;
        sigHash[sid] = h;
        sigOcc[sid] = occ;
        sigBuckets[slot] = sid;
        return sid;
    }

    private void growSigs() {
        int newCap = sigCap * 2;
        sigPoolOff = Arrays.copyOf(sigPoolOff, newCap);
        sigCaLen = Arrays.copyOf(sigCaLen, newCap);
        sigEscLen = Arrays.copyOf(sigEscLen, newCap);
        sigHash = Arrays.copyOf(sigHash, newCap);
        sigOcc = Arrays.copyOf(sigOcc, newCap);
        int newMask = newCap * 2 - 1;
        int[] nb = new int[newCap * 2];
        Arrays.fill(nb, -1);
        for (int s = 0; s < sigCount; s++) {
            int slot = mixInt(sigHash[s]) & newMask;
            while (nb[slot] != -1) slot = (slot + 1) & newMask;
            nb[slot] = s;
        }
        sigBuckets = nb;
        sigCap = newCap;
    }

    private static boolean eqSlice(int[] arr, int off, int[] other, int len) {
        for (int i = 0; i < len; i++) {
            if (arr[off + i] != other[i]) return false;
        }
        return true;
    }

    private static int mixInt(int x) {
        x = ((x >>> 16) ^ x) * 0x45d9f3b;
        x = ((x >>> 16) ^ x) * 0x45d9f3b;
        return (x >>> 16) ^ x;
    }

    private static int mixLong(long x) {
        x ^= (x >>> 33);
        x *= 0xff51afd7ed558ccdL;
        x ^= (x >>> 33);
        x *= 0xc4ceb9fe1a85ec53L;
        x ^= (x >>> 33);
        return (int) x;
    }

    private static int nextPow2(int v) {
        int n = 1;
        while (n < v) n <<= 1;
        return n;
    }

    @Override
    public void close() throws IOException {
        out.close();
    }

    // Returns dirAndFlags (>= 0) on Class A match, writing (bx, by, bz) to outUv[0..2] and aoByte to outAo[0].
    private static int tryClassifyClassA(QuadData quads, int q, int anchorX, int anchorZ,
                                         boolean compactLC, int[] mappedUv, int[] outAo, VectorM3f unused) {
        int qp = q * 12;
        if (quads.position[qp + 6] == quads.position[qp + 9] &&
                quads.position[qp + 7] == quads.position[qp + 10] &&
                quads.position[qp + 8] == quads.position[qp + 11]) {
            return -1;
        }

        int sl = quads.sunlight[q] & 0xFF;
        int bl = quads.blocklight[q] & 0xFF;
        if (sl > 15 || bl > 15) return -1;

        int qn = q * 3;
        byte nx = quads.normal[qn], ny = quads.normal[qn + 1], nz = quads.normal[qn + 2];
        int dir = matchAxisDir(nx, ny, nz);
        if (dir < 0) return -1;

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
            if (Math.abs(cp - p0) > 1e-4f) return -1;
            if (cu < uMin) uMin = cu;
            if (cu > uMax) uMax = cu;
            if (cv < vMin) vMin = cv;
            if (cv > vMax) vMax = cv;
        }
        if (!isIntGrid(p0) || !isIntGrid(uMin) || !isIntGrid(vMin)) return -1;
        if (Math.abs((uMax - uMin) - 1.0f) > 1e-4f || Math.abs((vMax - vMin) - 1.0f) > 1e-4f) return -1;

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
        if (startShift < 0) return -1;

        for (int k = 0; k < 4; k++) {
            int expectedU = baseCorners[(startShift + k) & 3][0];
            int expectedV = baseCorners[(startShift + k) & 3][1];
            float actualU = quads.position[qp + k * 3 + au] - uMin;
            float actualV = quads.position[qp + k * 3 + av] - vMin;
            if (Math.abs(actualU - expectedU) > 1e-4f || Math.abs(actualV - expectedV) > 1e-4f) {
                return -1;
            }
        }

        // A1: In compact/clientAO mode, canonicalize diagFlip=0 (JS picks brighter AO diagonal).
        int diagFlip = compactLC ? 0 : (startShift & 1);
        int emitOffset = compactLC ? startShift : ((startShift - diagFlip) & 3);

        int qa = q * 4;
        int qu = q * 8;
        int aoByte = 0;
        for (int m = 0; m < 4; m++) {
            int srcK = (m + (4 - emitOffset)) & 3;
            int aoVal = quads.ao[qa + srcK] & 0xFF;
            int ao2 = aoTo2Bits(aoVal);
            if (ao2 < 0) return -1;
            aoByte |= (ao2 << (m * 2));

            float fu = quads.uv[qu + srcK * 2];
            float fv = quads.uv[qu + srcK * 2 + 1];
            if (!isIntGrid(fu) || !isIntGrid(fv)) return -1;
            int iu = Math.round(fu), iv = Math.round(fv);
            if ((iu != 0 && iu != 1) || (iv != 0 && iv != 1)) return -1;
            mappedUv[m * 2] = iu;
            mappedUv[m * 2 + 1] = iv;
        }

        int uvId = matchUvMap8(mappedUv);
        if (uvId < 0) return -1;

        // Compute owning voxel (bx, by, bz) and return in mappedUv[0..2]
        int c0 = 0, c1 = 0, c2 = 0;
        int pc = ((dir & 1) == 0) ? (plane - 1) : plane;
        if (ac == 0) c0 = pc; else if (ac == 1) c1 = pc; else c2 = pc;
        if (au == 0) c0 = u0; else if (au == 1) c1 = u0; else c2 = u0;
        if (av == 0) c0 = v0; else if (av == 1) c1 = v0; else c2 = v0;
        mappedUv[0] = c0;
        mappedUv[1] = c1;
        mappedUv[2] = c2;
        outAo[0] = aoByte;

        // A2: Unbake VariantSet equal-weight pure Y-rot on +Y/-Y faces
        int randYRot4Bit = 0;
        if (compactLC && quads.randomYRot4[q] && (dir == 2 || dir == 3)) {
            int rot = VariantSet.yRotStep(anchorX + c0, c1, anchorZ + c2);
            int uvRot = (dir == 2) ? ((uvId - rot) & 3) : ((uvId + rot) & 3);
            uvId = (uvId & 4) | uvRot;
            randYRot4Bit = 1;
        }

        return (dir & 0x07) | ((uvId & 0x07) << 3) | ((diagFlip & 0x01) << 6) | (randYRot4Bit << 7);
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
        int[] pairOut = new int[6];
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
                        Math.abs(nA.z - nB.z) < 1e-4f &&
                        findQuadPairing(t, t + 1, pos, uv, ao, pairOut)) {
                    tA = pairOut[0];
                    tB = pairOut[1];
                    pairedV0 = pairOut[2];
                    pairedV1 = pairOut[3];
                    pairedV2 = pairOut[4];
                    pairedV3 = pairOut[5];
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

    private static boolean findQuadPairing(int t1, int t2, float[] pos, float[] uv, float[] ao, int[] out) {
        return tryPairOrder(t1, t2, pos, uv, ao, out) || tryPairOrder(t2, t1, pos, uv, ao, out);
    }

    private static boolean tryPairOrder(int tA, int tB, float[] pos, float[] uv, float[] ao, int[] out) {
        int baseA = tA * 3;
        int baseB = tB * 3;
        for (int i = 0; i < 3; i++) {
            int i2 = (i + 2) % 3;
            for (int j = 0; j < 3; j++) {
                int j1 = (j + 1) % 3;
                if (sameVertex(baseA + i, baseB + j, pos, uv, ao) &&
                        sameVertex(baseA + i2, baseB + j1, pos, uv, ao)) {
                    out[0] = tA;
                    out[1] = tB;
                    out[2] = i;
                    out[3] = (i + 1) % 3;
                    out[4] = i2;
                    out[5] = (j + 2) % 3;
                    return true;
                }
            }
        }
        return false;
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
