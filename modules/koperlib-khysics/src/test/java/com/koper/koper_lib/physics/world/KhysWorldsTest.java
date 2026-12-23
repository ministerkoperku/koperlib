package com.koper.koper_lib.physics.world;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

// level keys need a ServerLevel, so the level-facing parts are covered by the gametests; this pins
// the body bookkeeping and the session close
class KhysWorldsTest {

    @Test
    void bodiesAreCountedPerLevelAndIdempotent() {
        var worlds = new KhysWorlds();
        worlds.bodyAdded("save/overworld", 1);
        worlds.bodyAdded("save/overworld", 1);
        worlds.bodyAdded("save/overworld", 2);
        worlds.bodyAdded("save/nether", 3);
        assertEquals(2, worlds.bodyCount("save/overworld"));
        worlds.bodyRemoved("save/overworld", 1);
        worlds.bodyRemoved("save/overworld", 9);
        assertEquals(1, worlds.bodyCount("save/overworld"));
        assertEquals(1, worlds.bodyCount("save/nether"));
        assertEquals(0, worlds.bodyCount("save/end"));
    }

    @Test
    void closeDestroysEveryWorldEvenWhenOneFails() throws ReflectiveOperationException {
        var worlds = new KhysWorlds();
        handles(worlds).put("a/overworld", 11L);
        handles(worlds).put("a/nether", 12L);
        handles(worlds).put("a/end", 13L);
        worlds.bodyAdded("a/overworld", 1);
        List<Long> destroyed = new ArrayList<>();
        var failure = assertThrows(IllegalStateException.class, () -> worlds.close(h -> {
            destroyed.add(h);
            if (h == 12L) throw new IllegalStateException("native refused");
        }));
        assertEquals("native refused", failure.getMessage());
        assertEquals(3, destroyed.size());
        assertTrue(worlds.handles().isEmpty());
        assertEquals(0, worlds.bodyCount("a/overworld"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Long> handles(KhysWorlds worlds) throws ReflectiveOperationException {
        Field field = KhysWorlds.class.getDeclaredField("handles");
        field.setAccessible(true);
        return (Map<String, Long>) field.get(worlds);
    }
}
