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

import de.bluecolored.bluemap.core.util.Key;
import de.bluecolored.bluemap.core.util.Keyed;
import de.bluecolored.bluemap.core.util.Registry;

import java.io.IOException;
import java.io.OutputStream;

public interface HiresFormat extends Keyed {

    HiresFormat BMT = new HiresFormat() {
        private static final Key KEY = Key.bluemap("bmt");

        @Override
        public Key getKey() {
            return KEY;
        }

        @Override
        public String getId() {
            return "bmt";
        }

        @Override
        public String getFileSuffix() {
            return ".bmt";
        }

        @Override
        public String getMimeType() {
            return "application/octet-stream";
        }

        @Override
        public boolean usesCompactClientPipeline() {
            return true;
        }

        @Override
        public void write(ArrayTileModel model, int anchorX, int anchorZ,
                          int[] haloLx, int[] haloLy, int[] haloLz, int haloCount,
                          OutputStream out) throws IOException {
            try (BMTWriter writer = new BMTWriter(out, true)) {
                writer.write(model, anchorX, anchorZ, haloLx, haloLy, haloLz, haloCount);
            }
        }
    };

    HiresFormat PRBM = new HiresFormat() {
        private static final Key KEY = Key.bluemap("prbm");

        @Override
        public Key getKey() {
            return KEY;
        }

        @Override
        public String getId() {
            return "prbm";
        }

        @Override
        public String getFileSuffix() {
            return ".prbm";
        }

        @Override
        public String getMimeType() {
            return "application/octet-stream";
        }

        @Override
        public boolean usesCompactClientPipeline() {
            return false;
        }

        @Override
        public void write(ArrayTileModel model, int anchorX, int anchorZ,
                          int[] haloLx, int[] haloLy, int[] haloLz, int haloCount,
                          OutputStream out) throws IOException {
            model.sort();
            try (PRBMWriter writer = new PRBMWriter(out)) {
                writer.write(model);
            }
        }
    };

    Registry<HiresFormat> REGISTRY = new Registry<>(
            BMT,
            PRBM
    );

    String getId();

    String getFileSuffix();

    String getMimeType();

    /**
     * When true, enables compact client-side pipeline optimizations (skipping server testAo,
     * keeping plant randomOffset unbaked via 0x10 flag, emitting 1-block halo occluders).
     */
    boolean usesCompactClientPipeline();

    void write(ArrayTileModel model, int anchorX, int anchorZ,
               int[] haloLx, int[] haloLy, int[] haloLz, int haloCount,
               OutputStream out) throws IOException;

    default void write(ArrayTileModel model, OutputStream out) throws IOException {
        write(model, 0, 0, null, null, null, 0, out);
    }

}
