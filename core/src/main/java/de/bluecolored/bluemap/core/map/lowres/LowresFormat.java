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

import de.bluecolored.bluemap.core.util.Key;
import de.bluecolored.bluemap.core.util.Keyed;
import de.bluecolored.bluemap.core.util.Registry;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public interface LowresFormat extends Keyed {

    LowresFormat PNG = new LowresFormat() {
        private static final Key KEY = Key.bluemap("png");

        @Override
        public Key getKey() {
            return KEY;
        }

        @Override
        public String getId() {
            return "png";
        }

        @Override
        public String getFileSuffix() {
            return ".png";
        }

        @Override
        public String getMimeType() {
            return "image/png";
        }

        @Override
        public void write(BufferedImage image, OutputStream out) throws IOException {
            ImageIO.write(image, "png", out);
        }

        @Override
        public BufferedImage read(InputStream in) throws IOException {
            BufferedImage image = ImageIO.read(in);
            if (image == null) {
                throw new IOException("No registered ImageReader is able to read the PNG image-stream");
            }
            return image;
        }
    };

    Registry<LowresFormat> REGISTRY = new Registry<>(
            PNG
    );

    String getId();

    String getFileSuffix();

    String getMimeType();

    void write(BufferedImage image, OutputStream out) throws IOException;

    BufferedImage read(InputStream in) throws IOException;

}
