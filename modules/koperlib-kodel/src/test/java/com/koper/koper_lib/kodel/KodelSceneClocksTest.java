package com.koper.koper_lib.kodel;

import com.koper.koper_lib.api.core.KenderModelScene;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KodelSceneClocksTest {
    @AfterEach
    void clear() { KenderModelScene.clear(); }

    @Test
    void triggeredClipsKeepSeparateTimelinesForOwnersAndCells() {
        var clocks = new KodelSceneClocks();
        var a = owner();
        var b = owner();
        assertEquals(0, clocks.time(a, BlockPos.ZERO, "open", "idle", 10));
        assertEquals(2, clocks.time(a, BlockPos.ZERO, "open", "idle", 12));
        assertEquals(0, clocks.time(b, BlockPos.ZERO, "open", "idle", 12));
        assertEquals(0, clocks.time(a, new BlockPos(1, 0, 0), "open", "idle", 12));
        assertEquals(0, clocks.time(a, BlockPos.ZERO, "close", "idle", 13));
        assertEquals(14, clocks.time(a, BlockPos.ZERO, "idle", "idle", 14));
        assertEquals(0, clocks.time(a, BlockPos.ZERO, "close", "idle", 15),
            "returning through the default clip must restart a triggered clip");
    }

    @Test
    void disposingOneOwnerClearsOnlyItsClock() {
        var clocks = new KodelSceneClocks();
        var a = owner();
        var b = owner();
        clocks.time(a, BlockPos.ZERO, "open", "idle", 10);
        clocks.time(b, BlockPos.ZERO, "open", "idle", 10);
        clocks.dispose(a);
        assertEquals(0, clocks.time(a, BlockPos.ZERO, "open", "idle", 12));
        assertEquals(2, clocks.time(b, BlockPos.ZERO, "open", "idle", 12));
        clocks.clear();
        assertEquals(0, clocks.time(b, BlockPos.ZERO, "open", "idle", 14));
    }

    private static KenderModelScene.Owner owner() {
        return KenderModelScene.owner(Identifier.parse("create:contraption"), UUID.randomUUID());
    }
}
