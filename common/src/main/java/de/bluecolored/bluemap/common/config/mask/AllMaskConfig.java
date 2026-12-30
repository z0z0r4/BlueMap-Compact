package de.bluecolored.bluemap.common.config.mask;

import de.bluecolored.bluemap.core.map.mask.Mask;
import org.spongepowered.configurate.objectmapping.ConfigSerializable;

@ConfigSerializable
public class AllMaskConfig extends MaskConfig {

    @Override
    public Mask createMask() {
        return Mask.ALL;
    }

}
