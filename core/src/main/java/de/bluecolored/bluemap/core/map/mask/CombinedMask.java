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
package de.bluecolored.bluemap.core.map.mask;

import de.bluecolored.bluemap.core.util.Tristate;
import lombok.RequiredArgsConstructor;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Sequential boolean mask combiner supporting {@link Op#OR}, {@link Op#AND}, and {@link Op#NOT},
 * accelerated by a lazy {@code 256x256} spatial bucket index so thousands of circles/boxes
 * evaluate in {@code O(1)} without per-query allocations.
 */
@RequiredArgsConstructor
public class CombinedMask implements Mask {

    public enum Op {
        OR,
        AND,
        NOT
    }

    private static final int GRID_THRESHOLD = 8;
    private static final int BUCKET_SHIFT = 8; // 256x256 blocks per spatial bucket
    private static final int MAX_BUCKETS_PER_LAYER = 1024; // up to 8192x8192 blocks (~R=4096) indexed per layer

    private final List<MaskLayer> layers = new ArrayList<>();
    private volatile @Nullable CompiledIndex compiledIndex;

    public static CombinedMask ofAll() {
        CombinedMask cm = new CombinedMask();
        cm.add(ALL, Op.OR);
        return cm;
    }

    public void add(Mask mask, boolean value) {
        add(mask, value ? Op.OR : Op.NOT);
    }

    public void add(Mask mask, Op op) {
        if (op != Op.OR && layers.isEmpty()) {
            layers.add(new MaskLayer(ALL, Op.OR));
        }
        layers.add(new MaskLayer(mask, op));
        compiledIndex = null;
    }

    public void addLayerRaw(Mask mask, boolean value) {
        addLayerRaw(mask, value ? Op.OR : Op.NOT);
    }

    public void addLayerRaw(Mask mask, Op op) {
        layers.add(new MaskLayer(mask, op));
        compiledIndex = null;
    }

    public List<MaskLayer> getLayers() {
        return Collections.unmodifiableList(layers);
    }

    public int size() {
        return layers.size();
    }

    private CompiledIndex index() {
        int epoch = ActivityMask.currentBindEpoch();
        CompiledIndex idx = this.compiledIndex;
        if (idx != null && idx.bindEpoch == epoch) return idx;
        idx = CompiledIndex.build(this.layers, epoch);
        this.compiledIndex = idx;
        return idx;
    }

    @Override
    public boolean test(int x, int y, int z) {
        if (layers.isEmpty()) return true;
        CompiledIndex idx = index();
        if (x < idx.totalMinX || x > idx.totalMaxX || z < idx.totalMinZ || z > idx.totalMaxZ) {
            return false;
        }
        int[] candidates = idx.candidatesForPoint(x, z);
        for (int k = 0; k < candidates.length; k++) {
            int i = candidates[k];
            if (x < idx.lMinX[i] || x > idx.lMaxX[i] || z < idx.lMinZ[i] || z > idx.lMaxZ[i]) continue;
            boolean hit = idx.masks[i].test(x, y, z);
            Op op = idx.ops[i];
            if (op == Op.OR) {
                if (hit) return true;
            } else if (op == Op.NOT) {
                if (hit) return false;
            } else { // Op.AND
                if (!hit) return false;
            }
        }
        return false;
    }

    @Override
    public Tristate test(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (layers.isEmpty()) return Tristate.TRUE;
        CompiledIndex idx = index();
        if (idx.totalMinX > idx.totalMaxX
                || maxX < idx.totalMinX || minX > idx.totalMaxX
                || maxZ < idx.totalMinZ || minZ > idx.totalMaxZ) {
            return Tristate.FALSE;
        }
        int[] candidates = idx.candidatesForBox(minX, minZ, maxX, maxZ);
        return evalTristateBackward(idx, candidates, candidates.length - 1, 0, minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Evaluates {@code candidates[pos .. endPos]} where {@code candidates} is sorted in descending layer index order!
     * ({@code candidates[0]} is the highest/last layer index, {@code candidates[len-1]} is the lowest/earliest layer index.)
     */
    private static Tristate evalTristateBackward(
            CompiledIndex idx,
            int[] candidates,
            int endIdx,
            int curPos,
            int minX, int minY, int minZ, int maxX, int maxY, int maxZ
    ) {
        boolean pendingUndefinedOr = false;
        boolean pendingUndefinedAnd = false;

        for (int k = curPos; k <= endIdx; k++) {
            int i = candidates[k];
            Op op = idx.ops[i];
            Tristate m;
            if (maxX < idx.lMinX[i] || minX > idx.lMaxX[i] || maxZ < idx.lMinZ[i] || minZ > idx.lMaxZ[i]) {
                m = Tristate.FALSE;
            } else {
                m = idx.masks[i].test(minX, minY, minZ, maxX, maxY, maxZ);
            }

            if (op == Op.OR) {
                if (m == Tristate.TRUE) {
                    return pendingUndefinedAnd ? Tristate.UNDEFINED : Tristate.TRUE;
                }
                if (m == Tristate.UNDEFINED) {
                    pendingUndefinedOr = true;
                }
            } else if (op == Op.NOT) {
                if (m == Tristate.TRUE) {
                    return pendingUndefinedOr ? Tristate.UNDEFINED : Tristate.FALSE;
                }
                if (m == Tristate.UNDEFINED) {
                    pendingUndefinedAnd = true;
                }
            } else { // Op.AND
                if (m == Tristate.FALSE) {
                    return pendingUndefinedOr ? Tristate.UNDEFINED : Tristate.FALSE;
                }
                if (m == Tristate.UNDEFINED) {
                    pendingUndefinedAnd = true;
                }
            }
        }

        // Base accumulator before layer 0 is FALSE (since layer 0 is guaranteed Op.OR by add())
        return pendingUndefinedOr ? Tristate.UNDEFINED : Tristate.FALSE;
    }

    @Override
    public Mask submask(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (layers.isEmpty()) return ALL;
        CompiledIndex idx = index();
        if (idx.totalMinX > idx.totalMaxX
                || maxX < idx.totalMinX || minX > idx.totalMaxX
                || maxZ < idx.totalMinZ || minZ > idx.totalMaxZ) {
            return NONE;
        }

        int[] candidates = idx.candidatesForBox(minX, minZ, maxX, maxZ);
        if (candidates.length == 0) return NONE;

        // Fast backward pass both checks overall Tristate AND finds the earliest short-circuit layer!
        Tristate overall = evalTristateBackward(idx, candidates, candidates.length - 1, 0, minX, minY, minZ, maxX, maxY, maxZ);
        if (overall == Tristate.TRUE) return ALL;
        if (overall == Tristate.FALSE) return NONE;

        // Build compact submask in ascending layer order (candidates is descending: iterate k = len-1 down to 0)
        CombinedMask optimized = new CombinedMask();
        boolean prefixConstFalse = true;
        boolean prefixConstTrue = false;

        for (int k = candidates.length - 1; k >= 0; k--) {
            int i = candidates[k];
            Op op = idx.ops[i];
            Mask sub;
            if (maxX < idx.lMinX[i] || minX > idx.lMaxX[i] || maxZ < idx.lMinZ[i] || minZ > idx.lMaxZ[i]) {
                sub = NONE;
            } else {
                sub = idx.masks[i].submask(minX, minY, minZ, maxX, maxY, maxZ);
            }

            if (op == Op.OR) {
                if (sub == NONE || prefixConstTrue) continue;
                if (sub == ALL) {
                    optimized = new CombinedMask();
                    prefixConstFalse = false;
                    prefixConstTrue = true;
                    continue;
                }
                if (prefixConstFalse) {
                    optimized = new CombinedMask();
                    optimized.addLayerRaw(sub, Op.OR);
                    prefixConstFalse = false;
                } else {
                    optimized.addLayerRaw(sub, Op.OR);
                }
            } else if (op == Op.NOT) {
                if (sub == NONE || prefixConstFalse) continue;
                if (sub == ALL) {
                    optimized = new CombinedMask();
                    prefixConstFalse = true;
                    prefixConstTrue = false;
                    continue;
                }
                if (prefixConstTrue) {
                    optimized = CombinedMask.ofAll();
                    prefixConstTrue = false;
                }
                optimized.addLayerRaw(sub, Op.NOT);
            } else { // Op.AND
                if (sub == ALL || prefixConstFalse) continue;
                if (sub == NONE) {
                    optimized = new CombinedMask();
                    prefixConstFalse = true;
                    prefixConstTrue = false;
                    continue;
                }
                if (prefixConstTrue) {
                    optimized = new CombinedMask();
                    optimized.addLayerRaw(sub, Op.OR);
                    prefixConstTrue = false;
                } else {
                    optimized.addLayerRaw(sub, Op.AND);
                }
            }
        }

        if (prefixConstTrue) return ALL;
        if (prefixConstFalse || optimized.layers.isEmpty()) return NONE;
        if (optimized.layers.size() == 1 && optimized.layers.getFirst().op() == Op.OR) {
            return optimized.layers.getFirst().mask();
        }
        return optimized;
    }

    @Override
    public boolean isEdge(int minX, int minZ, int maxX, int maxZ) {
        if (layers.isEmpty()) return false;
        CompiledIndex idx = index();
        if (idx.totalMinX > idx.totalMaxX
                || maxX < idx.totalMinX || minX > idx.totalMaxX
                || maxZ < idx.totalMinZ || minZ > idx.totalMaxZ) {
            return false;
        }
        int[] candidates = idx.candidatesForBox(minX, minZ, maxX, maxZ);
        for (int k = 0; k < candidates.length; k++) {
            int i = candidates[k];
            if (maxX < idx.lMinX[i] || minX > idx.lMaxX[i] || maxZ < idx.lMinZ[i] || minZ > idx.lMaxZ[i]) continue;
            if (idx.masks[i].isEdge(minX, minZ, maxX, maxZ)) return true;
        }
        return false;
    }

    @Override public int boundMinX() { return layers.isEmpty() ? Integer.MIN_VALUE : index().totalMinX; }
    @Override public int boundMinZ() { return layers.isEmpty() ? Integer.MIN_VALUE : index().totalMinZ; }
    @Override public int boundMaxX() { return layers.isEmpty() ? Integer.MAX_VALUE : index().totalMaxX; }
    @Override public int boundMaxZ() { return layers.isEmpty() ? Integer.MAX_VALUE : index().totalMaxZ; }

    public record MaskLayer(Mask mask, Op op) {
        public boolean value() {
            return op != Op.NOT;
        }
    }

    private static final class CompiledIndex {
        final int bindEpoch;
        final Mask[] masks;
        final Op[] ops;
        final int[] lMinX, lMinZ, lMaxX, lMaxZ;
        final int totalMinX, totalMinZ, totalMaxX, totalMaxZ;
        final int[] allDescending;
        final int[] globalDescending;
        final @Nullable Map<Long, int[]> buckets; // bucketKey -> descending layer indices (already merged with globalDescending!)

        private CompiledIndex(
                int bindEpoch,
                Mask[] masks,
                Op[] ops,
                int[] lMinX, int[] lMinZ, int[] lMaxX, int[] lMaxZ,
                int totalMinX, int totalMinZ, int totalMaxX, int totalMaxZ,
                int[] allDescending,
                int[] globalDescending,
                @Nullable Map<Long, int[]> buckets
        ) {
            this.bindEpoch = bindEpoch;
            this.masks = masks;
            this.ops = ops;
            this.lMinX = lMinX;
            this.lMinZ = lMinZ;
            this.lMaxX = lMaxX;
            this.lMaxZ = lMaxZ;
            this.totalMinX = totalMinX;
            this.totalMinZ = totalMinZ;
            this.totalMaxX = totalMaxX;
            this.totalMaxZ = totalMaxZ;
            this.allDescending = allDescending;
            this.globalDescending = globalDescending;
            this.buckets = buckets;
        }

        static CompiledIndex build(List<MaskLayer> layerList, int bindEpoch) {
            int n = layerList.size();
            Mask[] masks = new Mask[n];
            Op[] ops = new Op[n];
            int[] lMinX = new int[n];
            int[] lMinZ = new int[n];
            int[] lMaxX = new int[n];
            int[] lMaxZ = new int[n];
            int[] allDesc = new int[n];

            // Compute progressive bounding box across OR / AND / NOT
            int curMinX = 1, curMinZ = 1, curMaxX = 0, curMaxZ = 0;

            for (int i = 0; i < n; i++) {
                MaskLayer ml = layerList.get(i);
                Mask m = ml.mask();
                Op op = ml.op();
                masks[i] = m;
                ops[i] = op;
                lMinX[i] = m.boundMinX();
                lMinZ[i] = m.boundMinZ();
                lMaxX[i] = m.boundMaxX();
                lMaxZ[i] = m.boundMaxZ();
                allDesc[n - 1 - i] = i;

                boolean mEmpty = lMinX[i] > lMaxX[i] || lMinZ[i] > lMaxZ[i];
                if (op == Op.OR) {
                    if (!mEmpty) {
                        if (curMinX > curMaxX) {
                            curMinX = lMinX[i];
                            curMinZ = lMinZ[i];
                            curMaxX = lMaxX[i];
                            curMaxZ = lMaxZ[i];
                        } else {
                            curMinX = Math.min(curMinX, lMinX[i]);
                            curMinZ = Math.min(curMinZ, lMinZ[i]);
                            curMaxX = Math.max(curMaxX, lMaxX[i]);
                            curMaxZ = Math.max(curMaxZ, lMaxZ[i]);
                        }
                    }
                } else if (op == Op.AND) {
                    if (mEmpty || curMinX > curMaxX) {
                        curMinX = 1;
                        curMinZ = 1;
                        curMaxX = 0;
                        curMaxZ = 0;
                    } else {
                        curMinX = Math.max(curMinX, lMinX[i]);
                        curMinZ = Math.max(curMinZ, lMinZ[i]);
                        curMaxX = Math.min(curMaxX, lMaxX[i]);
                        curMaxZ = Math.min(curMaxZ, lMaxZ[i]);
                        if (curMinX > curMaxX || curMinZ > curMaxZ) {
                            curMinX = 1;
                            curMinZ = 1;
                            curMaxX = 0;
                            curMaxZ = 0;
                        }
                    }
                }
                // Op.NOT conservatively preserves outer bounding box
            }

            if (n < GRID_THRESHOLD) {
                return new CompiledIndex(
                        bindEpoch, masks, ops, lMinX, lMinZ, lMaxX, lMaxZ,
                        curMinX, curMinZ, curMaxX, curMaxZ, allDesc, allDesc, null
                );
            }

            List<Integer> globals = new ArrayList<>();
            Map<Long, IntList> bucketMap = new HashMap<>();

            for (int i = 0; i < n; i++) {
                if (lMinX[i] > lMaxX[i] || lMinZ[i] > lMaxZ[i]) {
                    if (ops[i] == Op.AND) globals.add(i);
                    continue;
                }
                if (ops[i] == Op.AND) {
                    globals.add(i);
                    continue;
                }
                int bx0 = lMinX[i] >> BUCKET_SHIFT;
                int bx1 = lMaxX[i] >> BUCKET_SHIFT;
                int bz0 = lMinZ[i] >> BUCKET_SHIFT;
                int bz1 = lMaxZ[i] >> BUCKET_SHIFT;
                long spanX = (long) bx1 - (long) bx0 + 1L;
                long spanZ = (long) bz1 - (long) bz0 + 1L;
                if (spanX <= 0 || spanZ <= 0 || spanX > MAX_BUCKETS_PER_LAYER || spanZ > MAX_BUCKETS_PER_LAYER
                        || spanX * spanZ > MAX_BUCKETS_PER_LAYER) {
                    globals.add(i);
                } else {
                    for (int bx = bx0; bx <= bx1; bx++) {
                        for (int bz = bz0; bz <= bz1; bz++) {
                            bucketMap.computeIfAbsent(bucketKey(bx, bz), _ -> new IntList()).add(i);
                        }
                    }
                }
            }

            int[] globalDesc = new int[globals.size()];
            for (int k = 0; k < globals.size(); k++) {
                globalDesc[k] = globals.get(globals.size() - 1 - k);
            }

            Map<Long, int[]> finalizedBuckets = HashMap.newHashMap(bucketMap.size());
            for (Map.Entry<Long, IntList> e : bucketMap.entrySet()) {
                IntList localAsc = e.getValue();
                finalizedBuckets.put(e.getKey(), mergeDescending(localAsc, globals));
            }

            return new CompiledIndex(
                    bindEpoch, masks, ops, lMinX, lMinZ, lMaxX, lMaxZ,
                    curMinX, curMinZ, curMaxX, curMaxZ, allDesc, globalDesc, finalizedBuckets
            );
        }

        int[] candidatesForPoint(int x, int z) {
            if (buckets == null) return allDescending;
            int[] hit = buckets.get(bucketKey(x >> BUCKET_SHIFT, z >> BUCKET_SHIFT));
            return hit != null ? hit : globalDescending;
        }

        int[] candidatesForBox(int minX, int minZ, int maxX, int maxZ) {
            if (buckets == null) return allDescending;
            int bx0 = minX >> BUCKET_SHIFT;
            int bx1 = maxX >> BUCKET_SHIFT;
            int bz0 = minZ >> BUCKET_SHIFT;
            int bz1 = maxZ >> BUCKET_SHIFT;
            if (bx0 == bx1 && bz0 == bz1) {
                int[] hit = buckets.get(bucketKey(bx0, bz0));
                return hit != null ? hit : globalDescending;
            }
            long spanX = (long) bx1 - (long) bx0 + 1L;
            long spanZ = (long) bz1 - (long) bz0 + 1L;
            if (spanX <= 0 || spanZ <= 0 || spanX > 8 || spanZ > 8 || spanX * spanZ > 16) {
                return allDescending;
            }
            // Merge up to 16 bucket arrays in descending order
            int[] merged = globalDescending;
            for (int bx = bx0; bx <= bx1; bx++) {
                for (int bz = bz0; bz <= bz1; bz++) {
                    int[] hit = buckets.get(bucketKey(bx, bz));
                    if (hit != null && hit != globalDescending) {
                        merged = unionSortedDescending(merged, hit);
                    }
                }
            }
            return merged;
        }

        private static long bucketKey(int bx, int bz) {
            return (((long) bx) << 32) | (bz & 0xFFFFFFFFL);
        }

        private static int[] mergeDescending(IntList ascA, List<Integer> ascB) {
            int i = ascA.size - 1;
            int j = ascB.size() - 1;
            int[] out = new int[ascA.size + ascB.size()];
            int k = 0;
            while (i >= 0 && j >= 0) {
                int va = ascA.data[i];
                int vb = ascB.get(j);
                if (va > vb) {
                    out[k++] = va;
                    i--;
                } else if (vb > va) {
                    out[k++] = vb;
                    j--;
                } else {
                    out[k++] = va;
                    i--;
                    j--;
                }
            }
            while (i >= 0) out[k++] = ascA.data[i--];
            while (j >= 0) out[k++] = ascB.get(j--);
            return k == out.length ? out : Arrays.copyOf(out, k);
        }

        private static int[] unionSortedDescending(int[] a, int[] b) {
            if (a.length == 0) return b;
            if (b.length == 0) return a;
            int[] tmp = new int[a.length + b.length];
            int i = 0, j = 0, k = 0;
            while (i < a.length && j < b.length) {
                int va = a[i], vb = b[j];
                if (va > vb) {
                    tmp[k++] = va;
                    i++;
                } else if (vb > va) {
                    tmp[k++] = vb;
                    j++;
                } else {
                    tmp[k++] = va;
                    i++;
                    j++;
                }
            }
            while (i < a.length) tmp[k++] = a[i++];
            while (j < b.length) tmp[k++] = b[j++];
            return k == tmp.length ? tmp : Arrays.copyOf(tmp, k);
        }
    }

    private static final class IntList {
        int[] data = new int[4];
        int size = 0;

        void add(int v) {
            if (size == data.length) data = Arrays.copyOf(data, data.length * 2);
            data[size++] = v;
        }
    }

}
