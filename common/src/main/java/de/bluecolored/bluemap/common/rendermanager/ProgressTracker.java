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
package de.bluecolored.bluemap.common.rendermanager;

import java.util.Deque;
import java.util.LinkedList;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;

public class ProgressTracker {
    private static final AtomicInteger ID = new AtomicInteger(0);

    private record Sample(long deltaTime, double deltaProgress) {}

    private final Timer timer;
    private DoubleSupplier progressSupplier;
    private final int averagingCount;

    private long lastTime;
    private double lastProgress;

    private final Deque<Sample> samples;

    public ProgressTracker(long updateIntervall, int averagingCount) {
        this.timer = new Timer("BlueMap-ProgressTracker-Timer-" + ID.getAndIncrement(), true);
        this.progressSupplier = () -> 0d;
        this.averagingCount = averagingCount;
        this.samples = new LinkedList<>();

        this.timer.scheduleAtFixedRate(new TimerTask() {
            @Override
            public void run() {
                update();
            }
        }, updateIntervall, updateIntervall);
    }

    public synchronized void resetAndStart(DoubleSupplier progressSupplier) {
        this.progressSupplier = progressSupplier;
        this.lastTime = System.currentTimeMillis();
        this.lastProgress = progressSupplier.getAsDouble();
        this.samples.clear();
    }

    public synchronized long getAverageTimePerProgress() {
        long sumTime = 0L;
        double sumProgress = 0d;
        for (Sample sample : samples) {
            sumTime += sample.deltaTime();
            sumProgress += sample.deltaProgress();
        }
        if (sumProgress <= 1e-9d || sumTime <= 0L) return 0L;
        return (long) (sumTime / sumProgress);
    }

    private synchronized void update() {
        long now = System.currentTimeMillis();
        double progress = progressSupplier.getAsDouble();

        long deltaTime = now - lastTime;
        double deltaProgress = progress - lastProgress;

        if (deltaProgress < 0d) {
            this.samples.clear();
            this.lastTime = now;
            this.lastProgress = progress;
            return;
        }

        if (deltaProgress > 0d && deltaTime > 0L) {
            samples.addLast(new Sample(deltaTime, deltaProgress));
            while (samples.size() > averagingCount) samples.removeFirst();

            this.lastTime = now;
            this.lastProgress = progress;
        }
    }

    public void cancel() {
        timer.cancel();
    }

}
