package de.bluecolored.bluemap.common.rendermanager;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class MapUpdatePreparationTaskProgressTest {

    @Test
    public void testMidFlightProgressDoesNotReport100PercentWhenHasMoreWorkIsFalse() throws Exception {
        // Allocate instance via Unsafe or subclassing / reflection? Check fields on a minimal test harness:
        // Wait: BmMap is non-final! Or we can inspect MapUpdatePreparationTask's state machine directly via reflection
        // to simulate the exact mid-doWork() state (hasMoreWork=false, completed=false, scanningActivityMask=true).
        sun.misc.Unsafe unsafe = getUnsafe();
        MapUpdatePreparationTask task = (MapUpdatePreparationTask) unsafe.allocateInstance(MapUpdatePreparationTask.class);

        setField(task, "hasMoreWork", false);       // Immediately set false at start of doWork()
        setField(task, "completed", false);         // Still running doWork()!
        setField(task, "cancelled", false);
        setField(task, "scanningActivityMask", true);
        setField(task, "phaseDoneRegions", 48015);
        setField(task, "phaseTotalRegions", 75403);
        double expected = 48015.0 / 75403.0;
        setField(task, "progress", expected);

        assertFalse(task.hasMoreWork());
        assertEquals(expected, task.estimateProgress(), 1e-9);
        assertTrue(task.estimateProgress() < 0.65);

        // Once doWork() finishes (finally block sets completed=true), estimateProgress() returns 1.0
        setField(task, "scanningActivityMask", false);
        setField(task, "completed", true);
        assertEquals(1.0, task.estimateProgress(), 1e-9);
    }

    @Test
    public void testProgressTrackerComputesAccurateEtaAndResetsOnPhaseTransition() throws Exception {
        double[] currentProgress = {0.0};
        ProgressTracker tracker = new ProgressTracker(20, 12);
        try {
            tracker.resetAndStart(() -> currentProgress[0]);
            Thread.sleep(35);
            currentProgress[0] = 0.25;
            Thread.sleep(35);
            currentProgress[0] = 0.50;
            Thread.sleep(35);

            long timePerProgress = tracker.getAverageTimePerProgress();
            assertTrue(timePerProgress > 0L, "Expected positive timePerProgress while scanning");

            // Phase transition reset (1.0 -> 0.05) clears old samples cleanly
            currentProgress[0] = 0.05;
            Thread.sleep(35);
            assertEquals(0L, tracker.getAverageTimePerProgress());
        } finally {
            tracker.cancel();
        }
    }

    private static void setField(Object target, String name, Object val) throws Exception {
        Field f = MapUpdatePreparationTask.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, val);
    }

    private static sun.misc.Unsafe getUnsafe() throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (sun.misc.Unsafe) f.get(null);
    }

}
