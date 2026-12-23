package com.koper.koper_lib.api.core;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

// static state that belongs to the running world, emptied when its server has stopped. leaving a
// singleplayer world does not end the game: body ids start over, and a cooldown counted on an old
// world's clock blocked the same thing for hours in a young one
public final class KoperPerWorld {
    private static final List<Runnable> RESETS = new CopyOnWriteArrayList<>();

    static {
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> reset());
    }

    private KoperPerWorld() {}

    public static <T extends Map<?, ?>> T map(T map) {
        RESETS.add(map::clear);
        return map;
    }

    public static <T extends Collection<?>> T all(T collection) {
        RESETS.add(collection::clear);
        return collection;
    }

    public static void onClose(Runnable reset) {
        RESETS.add(reset);
    }

    static void reset() {
        for (Runnable reset : RESETS) {
            try {
                reset.run();
            } catch (RuntimeException failed) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperPerWorld] a reset failed", failed);
            }
        }
    }
}
