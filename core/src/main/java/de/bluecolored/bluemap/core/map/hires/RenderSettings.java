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

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.map.mask.Mask;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.util.Tristate;

import java.util.function.Predicate;

public interface RenderSettings {

    int getRemoveCavesBelowY();

    int getCaveDetectionOceanFloor();

    boolean isCaveDetectionUsesBlockLight();

    float getAmbientLight();

    default boolean isRenderEdges() {
        return true;
    }

    default int getEdgeLightStrength() { return 15; }

    default boolean isIgnoreMissingLightData() {
        return false;
    }

    default boolean isCompactClientPipeline() {
        return false;
    }

    /**
     * Active block-level render mask for the current render pass:
     * <ul>
     *   <li>3D hires pass: {@code !hiddenMask} (full 128x128 tile coverage with exact block/Y-level carving of {@code hidden-mask})</li>
     *   <li>2D top-only pass: {@code lowresMask AND !hiddenMask}</li>
     * </ul>
     */
    Mask getRenderMask();

    /**
     * Mask selecting where 3D hires models (plus their underlying 2D overview pixels) are rendered.
     */
    default Mask getHiresMask() {
        return Mask.ALL;
    }

    /**
     * Mask selecting where extra 2D top-only lowres terrain is rendered outside {@link #getHiresMask()}.
     */
    default Mask getLowresMask() {
        return Mask.NONE;
    }

    /**
     * Highest-priority exclusion mask removed from both 3D hires and 2D lowres rendering.
     */
    default Mask getHiddenMask() {
        return Mask.NONE;
    }

    default Mask getEffectiveHiresMask() {
        if (!isSaveHiresLayer()) return Mask.NONE;
        return Mask.andNot(getHiresMask(), getHiddenMask());
    }

    default Mask getEffectiveLowresMask() {
        return Mask.andNot(getLowresMask(), getHiddenMask());
    }

    default Mask getEffectiveAnyRenderMask() {
        Mask union = isSaveHiresLayer() ? Mask.or(getHiresMask(), getLowresMask()) : getLowresMask();
        return Mask.andNot(union, getHiddenMask());
    }

    default boolean isTileCompletelyHidden(Vector2i cell, Grid grid) {
        Mask hidden = getHiddenMask();
        if (hidden == Mask.NONE) return false;
        return hidden.test(
                grid.getCellMinX(cell.getX()), Integer.MIN_VALUE, grid.getCellMinY(cell.getY()),
                grid.getCellMaxX(cell.getX()), Integer.MAX_VALUE, grid.getCellMaxY(cell.getY())
        ) == Tristate.TRUE;
    }

    default boolean isCellHires(int cellX, int cellZ, Grid grid) {
        Mask m = getEffectiveHiresMask();
        if (m == Mask.NONE) return false;
        return m.test(
                grid.getCellMinX(cellX), Integer.MIN_VALUE, grid.getCellMinY(cellZ),
                grid.getCellMaxX(cellX), Integer.MAX_VALUE, grid.getCellMaxY(cellZ)
        ) != Tristate.FALSE;
    }

    default boolean isCellLowresOnly(int cellX, int cellZ, Grid grid) {
        if (isCellHires(cellX, cellZ, grid)) return false;
        Mask m = getEffectiveLowresMask();
        if (m == Mask.NONE) return false;
        return m.test(
                grid.getCellMinX(cellX), Integer.MIN_VALUE, grid.getCellMinY(cellZ),
                grid.getCellMaxX(cellX), Integer.MAX_VALUE, grid.getCellMaxY(cellZ)
        ) != Tristate.FALSE;
    }

    default boolean isCellAnyRendered(int cellX, int cellZ, Grid grid) {
        Mask m = getEffectiveAnyRenderMask();
        if (m == Mask.NONE) return false;
        return m.test(
                grid.getCellMinX(cellX), Integer.MIN_VALUE, grid.getCellMinY(cellZ),
                grid.getCellMaxX(cellX), Integer.MAX_VALUE, grid.getCellMaxY(cellZ)
        ) != Tristate.FALSE;
    }

    default boolean isInsideRenderBoundaries(int x, int z) {
        return getRenderMask().test(x, Integer.MIN_VALUE, z, x, Integer.MAX_VALUE, z).getOr(true);
    }

    default boolean isInsideRenderBoundaries(int x, int y, int z) {
        return getRenderMask().test(x, y, z);
    }

    default boolean isInsideRenderBoundaries(Vector2i cell, Grid grid, boolean allowPartiallyIncludedCells) {
        return getRenderMask().test(
                grid.getCellMinX(cell.getX()), Integer.MIN_VALUE, grid.getCellMinY(cell.getY()),
                grid.getCellMaxX(cell.getX()), Integer.MAX_VALUE, grid.getCellMaxY(cell.getY())
        ).getOr(allowPartiallyIncludedCells);
    }

    default Predicate<Vector2i> getCellRenderBoundariesFilter(Grid grid, boolean allowPartiallyIncludedCells) {
        if (allowPartiallyIncludedCells) {
            return cell -> isCellAnyRendered(cell.getX(), cell.getY(), grid);
        }
        return cell -> isInsideRenderBoundaries(cell, grid, false);
    }

    boolean isSaveHiresLayer();

    boolean isRenderTopOnly();

}
