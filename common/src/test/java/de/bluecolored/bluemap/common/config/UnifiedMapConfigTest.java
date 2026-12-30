package de.bluecolored.bluemap.common.config;

import de.bluecolored.bluemap.core.map.mask.ActivityMask;
import de.bluecolored.bluemap.core.map.mask.Mask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class UnifiedMapConfigTest {

    @TempDir
    Path tempDir;

    private MapConfig parseMapConfig(String hocon) throws Exception {
        Path file = tempDir.resolve("test-map.conf");
        Files.writeString(file, hocon);
        return new ConfigManager(tempDir).loadConfig("test-map", MapConfig.class);
    }

    @Test
    public void testUnifiedThreeMaskListsAndActivityAndOpParsing() throws Exception {
        MapConfig cfg = parseMapConfig("""
                world: "world"
                hires-mask: [
                  { type: "activity", min-inhabited-time: 6000, radius: 256 }
                  { type: "circle", center-x: 0, center-z: 0, radius: 4000 }
                  { op: "and", min-x: -10000, max-x: 10000, min-z: -10000, max-z: 10000 }
                ]
                lowres-mask: [
                  { type: "all" }
                ]
                hidden-mask: [
                  { min-x: 100, max-x: 200, min-z: 100, max-z: 200 }
                  { type: "circle", center-x: -500, center-z: 500, radius: 80 }
                ]
                """);
        cfg.checkLegacy();

        List<ActivityMask> acts = new ArrayList<>();
        ActivityMask.collect(cfg.getHiresMask(), acts);
        assertEquals(1, acts.size());
        assertEquals(6000L, acts.getFirst().getMinInhabitedTime());
        assertEquals(256, acts.getFirst().getRadius());

        assertSame(Mask.ALL, cfg.getLowresMask());
        assertTrue(cfg.getHiddenMask().test(150, 64, 150));
        assertTrue(cfg.getHiddenMask().test(-500, 64, 500));
        assertFalse(cfg.getHiddenMask().test(0, 64, 0));

        // Clipping op: "and" rejects coordinates outside [-10000..10000] even before ActivityMask is bound
        assertFalse(cfg.getHiresMask().test(20000, 64, 0));
    }

    @Test
    public void testDefaultAndEmptyMaskSemantics() throws Exception {
        // Omitted -> hires-mask defaults to ALL, lowres-mask & hidden-mask default to NONE
        MapConfig defCfg = parseMapConfig("world: \"world\"");
        defCfg.checkLegacy();
        assertSame(Mask.ALL, defCfg.getHiresMask());
        assertSame(Mask.NONE, defCfg.getLowresMask());
        assertSame(Mask.NONE, defCfg.getHiddenMask());

        // Explicit hires-mask: [] -> NONE (pure 2D map)
        MapConfig pure2D = parseMapConfig("""
                world: "world"
                hires-mask: []
                lowres-mask: [ { type: "all" } ]
                """);
        pure2D.checkLegacy();
        assertSame(Mask.NONE, pure2D.getHiresMask());
        assertSame(Mask.ALL, pure2D.getLowresMask());
    }

    @Test
    public void testCheckLegacyRejectsRetiredScatterOptions() throws Exception {
        MapConfig legacy1 = parseMapConfig("""
                world: "world"
                activity-mask-enabled: true
                """);
        assertThrows(ConfigurationException.class, legacy1::checkLegacy);

        MapConfig legacy2 = parseMapConfig("""
                world: "world"
                lowres-fill-masked: true
                """);
        assertThrows(ConfigurationException.class, legacy2::checkLegacy);

        MapConfig legacy3 = parseMapConfig("""
                world: "world"
                render-mask: [ { min-x: -100, max-x: 100 } ]
                """);
        assertThrows(ConfigurationException.class, legacy3::checkLegacy);

        MapConfig legacy4 = parseMapConfig("""
                world: "world"
                hidden-masks: []
                """);
        assertThrows(ConfigurationException.class, legacy4::checkLegacy);
    }

}
