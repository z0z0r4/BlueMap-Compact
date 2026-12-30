package de.bluecolored.bluemap.core.map.mask;

import com.flowpowered.math.vector.Vector2d;
import com.flowpowered.math.vector.Vector3i;
import de.bluecolored.bluemap.api.math.Shape;

import java.io.ByteArrayOutputStream;
import java.io.DataInput;
import java.io.DataInputStream;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic binary serialization and delta computation for mask lists ({@code hidden-mask}, {@code lowres-mask}).
 * Supports Format v2 ({@link CombinedMask.Op} + {@link ActivityMask}) while reading v1 seamlessly.
 */
public final class HiddenMaskIO {

    private static final byte MAGIC_0 = 'H';
    private static final byte MAGIC_1 = 'M';
    private static final byte FORMAT_V1 = 1;
    private static final byte FORMAT_V2 = 2;

    private static final byte TAG_NONE = 0;
    private static final byte TAG_ALL = 1;
    private static final byte TAG_BOX = 2;
    private static final byte TAG_ELLIPSE = 3;
    private static final byte TAG_POLYGON = 4;
    private static final byte TAG_BLUR = 5;
    private static final byte TAG_COMBINED = 6;
    private static final byte TAG_ACTIVITY = 7;

    private HiddenMaskIO() {}

    public static void write(Mask mask, OutputStream out) throws IOException {
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeByte(MAGIC_0);
        dos.writeByte(MAGIC_1);
        dos.writeByte(FORMAT_V2);
        writeMask(mask, dos);
        dos.flush();
    }

    public static Mask read(InputStream in) throws IOException {
        DataInputStream dis = new DataInputStream(in);
        byte m0 = dis.readByte();
        byte m1 = dis.readByte();
        byte ver = dis.readByte();
        if (m0 != MAGIC_0 || m1 != MAGIC_1 || (ver != FORMAT_V1 && ver != FORMAT_V2)) {
            throw new IOException("Invalid mask state header");
        }
        return readMask(dis, ver);
    }

    /**
     * Computes a bounding {@link Mask} covering all coordinates whose membership may have changed
     * between {@code prev} and {@code curr}. Returns {@link Mask#NONE} when unchanged.
     */
    public static Mask computeDeltaMask(Mask prev, Mask curr) {
        List<CombinedMask.MaskLayer> prevLayers = extractLayers(prev);
        List<CombinedMask.MaskLayer> currLayers = extractLayers(curr);
        if (prevLayers.isEmpty() && currLayers.isEmpty()) return Mask.NONE;

        boolean nonCommutative = false;
        List<LayerKey> prevKeys = new ArrayList<>(prevLayers.size());
        Map<LayerKey, Mask> prevMap = new LinkedHashMap<>();
        for (CombinedMask.MaskLayer layer : prevLayers) {
            if (layer.op() != CombinedMask.Op.OR) nonCommutative = true;
            LayerKey key = encodeLayerKey(layer);
            prevKeys.add(key);
            if (layer.mask() != Mask.NONE) {
                prevMap.put(key, layer.mask());
            }
        }

        List<LayerKey> currKeys = new ArrayList<>(currLayers.size());
        Map<LayerKey, Mask> currMap = new LinkedHashMap<>();
        for (CombinedMask.MaskLayer layer : currLayers) {
            if (layer.op() != CombinedMask.Op.OR) nonCommutative = true;
            LayerKey key = encodeLayerKey(layer);
            currKeys.add(key);
            if (layer.mask() != Mask.NONE) {
                currMap.put(key, layer.mask());
            }
        }

        if (nonCommutative) {
            if (prevKeys.equals(currKeys)) return Mask.NONE;
            CombinedMask union = new CombinedMask();
            Map<LayerKey, Mask> allShapes = new LinkedHashMap<>();
            allShapes.putAll(prevMap);
            allShapes.putAll(currMap);
            for (Mask m : allShapes.values()) {
                if (m == Mask.ALL) {
                    // e.g. synthetic base ALL when first op is NOT/AND: only Include ALL if no other shapes bound it
                    continue;
                }
                union.add(m, CombinedMask.Op.OR);
            }
            if (union.size() == 0) {
                return (prevMap.containsValue(Mask.ALL) || currMap.containsValue(Mask.ALL)) ? Mask.ALL : Mask.NONE;
            }
            return union;
        }

        // Pure OR union of shapes: order-independent symmetric difference
        CombinedMask delta = new CombinedMask();
        for (Map.Entry<LayerKey, Mask> e : prevMap.entrySet()) {
            if (!currMap.containsKey(e.getKey())) {
                if (e.getValue() == Mask.ALL) return Mask.ALL;
                delta.add(e.getValue(), CombinedMask.Op.OR);
            }
        }
        for (Map.Entry<LayerKey, Mask> e : currMap.entrySet()) {
            if (!prevMap.containsKey(e.getKey())) {
                if (e.getValue() == Mask.ALL) return Mask.ALL;
                delta.add(e.getValue(), CombinedMask.Op.OR);
            }
        }
        return delta.size() == 0 ? Mask.NONE : delta;
    }

    private static List<CombinedMask.MaskLayer> extractLayers(Mask mask) {
        if (mask == null || mask == Mask.NONE) return List.of();
        if (mask instanceof CombinedMask cm) {
            return cm.size() == 0 ? List.of() : cm.getLayers();
        }
        return List.of(new CombinedMask.MaskLayer(mask, CombinedMask.Op.OR));
    }

    private static LayerKey encodeLayerKey(CombinedMask.MaskLayer layer) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeByte(layer.op().ordinal());
            writeMask(layer.mask(), dos);
            dos.flush();
            return new LayerKey(baos.toByteArray());
        } catch (IOException ex) {
            throw new IllegalStateException("Unexpected IOException writing to ByteArrayOutputStream", ex);
        }
    }

    private static void writeMask(Mask mask, DataOutput out) throws IOException {
        if (mask == null || mask == Mask.NONE) {
            out.writeByte(TAG_NONE);
        } else if (mask == Mask.ALL) {
            out.writeByte(TAG_ALL);
        } else if (mask instanceof BoxMask box) {
            out.writeByte(TAG_BOX);
            Vector3i min = box.getMin();
            Vector3i max = box.getMax();
            out.writeInt(min.getX());
            out.writeInt(min.getY());
            out.writeInt(min.getZ());
            out.writeInt(max.getX());
            out.writeInt(max.getY());
            out.writeInt(max.getZ());
        } else if (mask instanceof EllipseMask ellipse) {
            out.writeByte(TAG_ELLIPSE);
            out.writeDouble(ellipse.getCenter().getX());
            out.writeDouble(ellipse.getCenter().getY());
            out.writeDouble(ellipse.getRadiusSquaredX());
            out.writeDouble(ellipse.getRadiusSquaredZ());
            out.writeInt(ellipse.getMinY());
            out.writeInt(ellipse.getMaxY());
        } else if (mask instanceof PolygonMask poly) {
            out.writeByte(TAG_POLYGON);
            Vector2d[] pts = poly.getShape().getPoints();
            out.writeInt(pts.length);
            for (Vector2d pt : pts) {
                out.writeDouble(pt.getX());
                out.writeDouble(pt.getY());
            }
            out.writeInt(poly.getMinY());
            out.writeInt(poly.getMaxY());
        } else if (mask instanceof BlurMask blur) {
            out.writeByte(TAG_BLUR);
            out.writeInt(blur.getSize());
            writeCombined(blur.getMasks(), out);
        } else if (mask instanceof ActivityMask act) {
            out.writeByte(TAG_ACTIVITY);
            out.writeLong(act.getMinInhabitedTime());
            out.writeInt(act.getRadius());
        } else if (mask instanceof CombinedMask cm) {
            if (cm.size() == 0) {
                out.writeByte(TAG_NONE);
            } else {
                out.writeByte(TAG_COMBINED);
                writeCombined(cm, out);
            }
        } else {
            throw new IOException("Unsupported mask type for HiddenMaskIO: " + mask.getClass().getName());
        }
    }

    private static void writeCombined(CombinedMask cm, DataOutput out) throws IOException {
        List<CombinedMask.MaskLayer> layers = cm.getLayers();
        out.writeInt(layers.size());
        for (CombinedMask.MaskLayer layer : layers) {
            out.writeByte(layer.op().ordinal());
            writeMask(layer.mask(), out);
        }
    }

    private static Mask readMask(DataInput in, byte ver) throws IOException {
        byte tag = in.readByte();
        return switch (tag) {
            case TAG_NONE -> Mask.NONE;
            case TAG_ALL -> Mask.ALL;
            case TAG_BOX -> new BoxMask(
                    new Vector3i(in.readInt(), in.readInt(), in.readInt()),
                    new Vector3i(in.readInt(), in.readInt(), in.readInt())
            );
            case TAG_ELLIPSE -> EllipseMask.fromRadiiSquared(
                    new Vector2d(in.readDouble(), in.readDouble()),
                    in.readDouble(),
                    in.readDouble(),
                    in.readInt(),
                    in.readInt()
            );
            case TAG_POLYGON -> {
                int n = in.readInt();
                if (n < 3 || n > 1_000_000) throw new IOException("Invalid polygon vertex count: " + n);
                Vector2d[] pts = new Vector2d[n];
                for (int i = 0; i < n; i++) {
                    pts[i] = new Vector2d(in.readDouble(), in.readDouble());
                }
                yield new PolygonMask(new Shape(pts), in.readInt(), in.readInt());
            }
            case TAG_BLUR -> {
                int size = in.readInt();
                CombinedMask inner = readCombined(in, ver);
                yield new BlurMask(inner, size);
            }
            case TAG_ACTIVITY -> new ActivityMask(in.readLong(), in.readInt());
            case TAG_COMBINED -> readCombined(in, ver);
            default -> throw new IOException("Unknown mask tag: " + tag);
        };
    }

    private static CombinedMask readCombined(DataInput in, byte ver) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > 1_000_000) throw new IOException("Invalid combined mask layer count: " + count);
        CombinedMask cm = new CombinedMask();
        CombinedMask.Op[] ops = CombinedMask.Op.values();
        for (int i = 0; i < count; i++) {
            CombinedMask.Op op;
            if (ver == FORMAT_V1) {
                op = in.readBoolean() ? CombinedMask.Op.OR : CombinedMask.Op.NOT;
            } else {
                int ord = in.readUnsignedByte();
                if (ord >= ops.length) throw new IOException("Invalid CombinedMask.Op ordinal: " + ord);
                op = ops[ord];
            }
            Mask sub = readMask(in, ver);
            cm.addLayerRaw(sub, op);
        }
        return cm;
    }

    private static final class LayerKey {
        private final byte[] bytes;
        private final int hash;

        LayerKey(byte[] bytes) {
            this.bytes = bytes;
            this.hash = Arrays.hashCode(bytes);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            return (this == obj) || (obj instanceof LayerKey other && Arrays.equals(this.bytes, other.bytes));
        }
    }

}
