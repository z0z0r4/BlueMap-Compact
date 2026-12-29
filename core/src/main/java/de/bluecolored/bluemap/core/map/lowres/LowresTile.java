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
package de.bluecolored.bluemap.core.map.lowres;

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.util.math.Color;
import lombok.Getter;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public class LowresTile {

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    private final BufferedImage texture;
    private final Vector2i size;

    @Getter
    private volatile boolean modified;

    public LowresTile(Vector2i tileSize) {
        this.size = tileSize.add(1, 1); // add 1 for seamless edges
        this.texture = new BufferedImage(this.size.getX(), this.size.getY() * 2, BufferedImage.TYPE_INT_ARGB);
        // Initialize bottom meta half to opaque black (alpha=255, height=0, blockLight=0)
        // so lossless codecs with default exact=0 (e.g. libwebp) never corrupt void meta RGB.
        int w = this.size.getX();
        int h = this.size.getY();
        if (this.texture.getRaster().getDataBuffer() instanceof DataBufferInt dbi) {
            int half = w * h;
            Arrays.fill(dbi.getData(), half, half * 2, 0xFF000000);
        } else {
            for (int y = h; y < h * 2; y++) {
                for (int x = 0; x < w; x++) {
                    this.texture.setRGB(x, y, 0xFF000000);
                }
            }
        }
        this.modified = false; // technically true, but no need to save empty tiles
    }

    public LowresTile(Vector2i tileSize, InputStream in) throws IOException {
        this(tileSize, in, LowresFormat.PNG);
    }

    public LowresTile(Vector2i tileSize, InputStream in, LowresFormat format) throws IOException {
        this.size = tileSize.add(1, 1); // add 1 for seamless edges
        BufferedImage loaded = format.read(in);
        this.modified = false;

        if (loaded == null) {
            throw new IOException("No registered ImageReader is able to read the image-stream");
        }

        int w = this.size.getX();
        int h = this.size.getY();
        if (loaded.getWidth() != w || loaded.getHeight() != h * 2) {
            throw new IOException("Size of tile does not match");
        }

        if (loaded.getType() != BufferedImage.TYPE_INT_ARGB) {
            BufferedImage argb = new BufferedImage(w, h * 2, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = argb.createGraphics();
            g.drawImage(loaded, 0, 0, null);
            g.dispose();
            this.texture = argb;
        } else {
            this.texture = loaded;
        }

        // Sanitize meta pixels corresponding to transparent/void color or alpha=0 meta pixels
        // (repairs existing WebP tiles encoded with exact=0 during incremental reloads).
        if (this.texture.getRaster().getDataBuffer() instanceof DataBufferInt dbi) {
            int[] data = dbi.getData();
            int half = w * h;
            for (int i = 0; i < half; i++) {
                int c = data[i];
                int m = data[half + i];
                if ((c >>> 24) == 0 || (m >>> 24) == 0) {
                    data[half + i] = 0xFF000000;
                }
            }
        } else {
            for (int z = 0; z < h; z++) {
                for (int x = 0; x < w; x++) {
                    int c = this.texture.getRGB(x, z);
                    int m = this.texture.getRGB(x, h + z);
                    if ((c >>> 24) == 0 || (m >>> 24) == 0) {
                        this.texture.setRGB(x, h + z, 0xFF000000);
                    }
                }
            }
        }
    }

    public void set(int x, int z, Color color, int height, int blockLight) {
        lock.readLock().lock();
        try {
            if (!modified) modified = true;
            texture.setRGB(x, z, color.straight().getInt());
            texture.setRGB(x, size.getY() + z,
                    (height & 0x0000FFFF) |
                            ((blockLight << 16) & 0x00FF0000) |
                            0xFF000000
            );
        } finally {
            lock.readLock().unlock();
        }
    }

    public void markModified() {
        modified = true;
    }

    public void clearModified() {
        modified = false;
    }

    /**
     * Returns true iff every color pixel in the top half of this lowres tile is fully transparent.
     */
    public boolean isEmpty() {
        lock.readLock().lock();
        try {
            int w = size.getX();
            int h = size.getY();
            if (texture.getRaster().getDataBuffer() instanceof DataBufferInt dbi) {
                int[] data = dbi.getData();
                int len = w * h;
                for (int i = 0; i < len; i++) {
                    if ((data[i] >>> 24) != 0) return false;
                }
                return true;
            }
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    if ((texture.getRGB(x, y) >>> 24) != 0) return false;
                }
            }
            return true;
        } finally {
            lock.readLock().unlock();
        }
    }

    public Color getColor(int x, int z, Color target) {
        return target.set(texture.getRGB(x, z));
    }

    public int getHeight(int x, int z) {
        int height = texture.getRGB(x, size.getY() + z) & 0x0000FFFF;
        if (height > 0x00008000)
            return height | 0xFFFF0000;
        return height;
    }

    public int getBlockLight(int x, int z) {
        return (texture.getRGB(x, size.getY() + z) & 0x00FF0000) >> 16;
    }

    public void save(OutputStream out) throws IOException {
        save(out, LowresFormat.PNG);
    }

    public void save(OutputStream out, LowresFormat format) throws IOException {
        lock.writeLock().lock();
        try {
            format.write(texture, out);
            modified = false;
        } finally {
            lock.writeLock().unlock();
        }
    }

}
