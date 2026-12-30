package de.bluecolored.bluemap.common.config.mask;

import de.bluecolored.bluemap.common.config.ConfigurationException;
import de.bluecolored.bluemap.core.map.mask.ActivityMask;
import de.bluecolored.bluemap.core.map.mask.Mask;
import lombok.Getter;
import org.spongepowered.configurate.objectmapping.ConfigSerializable;

@SuppressWarnings("FieldMayBeFinal")
@ConfigSerializable
@Getter
public class ActivityMaskConfig extends MaskConfig {

    private long minInhabitedTime = 6000L;
    private int radius = 128;

    @Override
    public Mask createMask() throws ConfigurationException {
        if (minInhabitedTime < 0) {
            throw new ConfigurationException("The activity-mask 'min-inhabited-time' must be >= 0.");
        }
        if (radius < 0) {
            throw new ConfigurationException("The activity-mask 'radius' must be >= 0.");
        }
        return new ActivityMask(minInhabitedTime, radius);
    }

}
