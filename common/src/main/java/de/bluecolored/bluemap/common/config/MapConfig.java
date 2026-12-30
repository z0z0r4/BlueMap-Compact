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
package de.bluecolored.bluemap.common.config;

import com.flowpowered.math.vector.Vector2i;
import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import de.bluecolored.bluemap.api.gson.MarkerGson;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.core.map.MapSettings;
import de.bluecolored.bluemap.core.map.mask.CombinedMask;
import de.bluecolored.bluemap.core.map.mask.Mask;
import de.bluecolored.bluemap.core.util.Key;
import de.bluecolored.bluemap.core.world.WorldLoaderType;
import lombok.AccessLevel;
import lombok.Getter;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.configurate.ConfigurateException;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.gson.GsonConfigurationLoader;
import org.spongepowered.configurate.loader.HeaderMode;
import org.spongepowered.configurate.objectmapping.ConfigSerializable;

import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.Map;

@SuppressWarnings({"FieldMayBeFinal", "FieldCanBeLocal"})
@ConfigSerializable
@Getter
public class MapConfig implements MapSettings {

    private WorldLoaderType loader = WorldLoaderType.ANVIL;
    @Nullable private Path world = null;
    @Nullable private Key dimension = null;
    @Nullable private Key dimensionType = null;

    @Nullable private String name = null;

    private int sorting = 0;

    private Vector2i startPos = Vector2i.ZERO;

    private String skyColor = "#7dabff";
    private String voidColor = "#000000";

    private float ambientLight = 0;
    private float skyLight = 1;

    private int removeCavesBelowY = 55;
    private int caveDetectionOceanFloor = 10000;
    private boolean caveDetectionUsesBlockLight = false;

    @Getter(AccessLevel.NONE)
    private CombinedMask hiresMask = CombinedMask.ofAll();

    @Getter(AccessLevel.NONE)
    private CombinedMask lowresMask = new CombinedMask();

    @Getter(AccessLevel.NONE)
    private CombinedMask hiddenMask = new CombinedMask();

    @Getter(AccessLevel.NONE)
    private transient @Nullable Mask cachedBlockRenderMask = null;

    @Getter(AccessLevel.NONE)
    private transient @Nullable Mask cachedEffectiveHiresMask = null;

    @Getter(AccessLevel.NONE)
    private transient @Nullable Mask cachedEffectiveLowresMask = null;

    @Getter(AccessLevel.NONE)
    private transient @Nullable Mask cachedEffectiveAnyMask = null;

    private boolean renderEdges = true;
    private int edgeLightStrength = 15;

    private boolean enablePerspectiveView = true;
    private boolean enableFlatView = true;
    private boolean enableFreeFlightView = true;
    private boolean enableHires = true;

    private boolean checkForRemovedRegions = true;

    private String storage = "file";

    private boolean ignoreMissingLightData = false;

    @Nullable private ConfigurationNode markerSets = null;

    // hidden config fields
    private int hiresTileSize = 128;
    private int lowresTileSize = 500;
    private int lodCount = 3;
    private int lodFactor = 5;

    private static Mask unwrapMask(@Nullable CombinedMask cm) {
        if (cm == null || cm.size() == 0) return Mask.NONE;
        if (cm.size() == 1) {
            CombinedMask.MaskLayer first = cm.getLayers().getFirst();
            if (first.op() == CombinedMask.Op.OR && first.mask() == Mask.ALL) return Mask.ALL;
        }
        return cm;
    }

    @Override
    public Mask getHiresMask() {
        if (!isSaveHiresLayer()) return Mask.NONE;
        return unwrapMask(hiresMask);
    }

    @Override
    public Mask getLowresMask() {
        if (isRenderTopOnly() && !isSaveHiresLayer() && (lowresMask == null || lowresMask.size() == 0)) {
            return unwrapMask(hiresMask);
        }
        return unwrapMask(lowresMask);
    }

    @Override
    public Mask getHiddenMask() {
        return (hiddenMask == null || hiddenMask.size() == 0) ? Mask.NONE : hiddenMask;
    }

    @Override
    public Mask getRenderMask() {
        Mask hidden = getHiddenMask();
        if (hidden == Mask.NONE) return Mask.ALL;
        Mask cached = cachedBlockRenderMask;
        if (cached == null) {
            cached = hidden.inverted();
            cachedBlockRenderMask = cached;
        }
        return cached;
    }

    @Override
    public Mask getEffectiveHiresMask() {
        Mask cached = cachedEffectiveHiresMask;
        if (cached == null) {
            cached = MapSettings.super.getEffectiveHiresMask();
            cachedEffectiveHiresMask = cached;
        }
        return cached;
    }

    @Override
    public Mask getEffectiveLowresMask() {
        Mask cached = cachedEffectiveLowresMask;
        if (cached == null) {
            cached = MapSettings.super.getEffectiveLowresMask();
            cachedEffectiveLowresMask = cached;
        }
        return cached;
    }

    @Override
    public Mask getEffectiveAnyRenderMask() {
        Mask cached = cachedEffectiveAnyMask;
        if (cached == null) {
            cached = MapSettings.super.getEffectiveAnyRenderMask();
            cachedEffectiveAnyMask = cached;
        }
        return cached;
    }

    /**
     * parse marker-config by converting it first from hocon to json and then loading it with MarkerGson
     */
    public Map<String, MarkerSet> parseMarkerSets() throws ConfigurationException {
        if (markerSets == null || markerSets.empty()) return Map.of();
        try {
            String markerJson = GsonConfigurationLoader.builder()
                    .headerMode(HeaderMode.NONE)
                    .lenient(false)
                    .indent(0)
                    .buildAndSaveString(markerSets);
            Gson gson = MarkerGson.addAdapters(new GsonBuilder())
                    .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_DASHES)
                    .create();
            Type markerSetType = new TypeToken<Map<String, MarkerSet>>() {}.getType();
            return gson.fromJson(markerJson, markerSetType);
        } catch (ConfigurateException | JsonParseException ex) {
            throw new ConfigurationException("Failed to parse marker-sets." +
                    "Make sure your marker-configuration for this map is valid.", ex);
        }
    }

    // ## legacy check ##
    @SuppressWarnings("unused")
    @Getter(AccessLevel.NONE)
    private @Nullable Integer minX, maxX, minZ, maxZ, minY, maxY;
    @SuppressWarnings("unused")
    @Getter(AccessLevel.NONE)
    private @Nullable ConfigurationNode renderMask, hiddenMasks;
    @SuppressWarnings("unused")
    @Getter(AccessLevel.NONE)
    private @Nullable Boolean activityMaskEnabled, lowresFillMasked;
    @SuppressWarnings("unused")
    @Getter(AccessLevel.NONE)
    private @Nullable Long minInhabitedTime, activityMinInhabitedTime;
    @SuppressWarnings("unused")
    @Getter(AccessLevel.NONE)
    private @Nullable Integer minInhabitedTimeRadius, activityRadius;

    public void checkLegacy() throws ConfigurationException {
        if (
                minX != null || maxX != null ||
                minZ != null || maxZ != null ||
                minY != null || maxY != null
        ) throw new ConfigurationException("""
                Your map-configuration uses retired BlueMap v3 min-x/max-x fields.
                Please migrate to hires-mask / lowres-mask / hidden-mask.
                """.trim());

        if (
                (renderMask != null && !renderMask.isNull()) ||
                (hiddenMasks != null && !hiddenMasks.isNull()) ||
                activityMaskEnabled != null ||
                activityMinInhabitedTime != null ||
                activityRadius != null ||
                lowresFillMasked != null ||
                minInhabitedTime != null ||
                minInhabitedTimeRadius != null
        ) throw new ConfigurationException("""
                Your map-configuration uses retired mask options (render-mask / hidden-masks / activity-mask-* / lowres-fill-masked / min-inhabited-time).
                BlueMap-Compact now uses three unified mask lists:
                  hires-mask:  [ { type: "activity", min-inhabited-time: 6000, radius: 256 }, { type: "circle", center-x: 0, center-z: 0, radius: 4000 } ]
                  lowres-mask: []   # or [ { type: "all" } ] to fill non-3D areas with 2D terrain
                  hidden-mask: []   # areas excluded from both 3D and 2D
                """.trim());
    }

}
