package com.koper.koper_lib.api.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

class KoperPerWorldTest {
    @Test
    void oneBrokenResetDoesNotKeepTheOthersFull() {
        KoperPerWorld.onClose(() -> { throw new IllegalStateException("broken on purpose"); });
        Map<Long, String> bodies = KoperPerWorld.map(new HashMap<>());
        List<String> queue = KoperPerWorld.all(new ArrayList<>());
        bodies.put(1L, "body of the old world");
        queue.add("task of the old world");
        KoperPerWorld.reset();
        assertTrue(bodies.isEmpty());
        assertTrue(queue.isEmpty());
    }
}
