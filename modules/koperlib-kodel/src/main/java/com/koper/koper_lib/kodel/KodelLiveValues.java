package com.koper.koper_lib.kodel;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Live numbers for a binding's {@code "by"} on a moving kontraption, read every frame on the client.
 *
 * <p>A blockstate number reaches the client once per server tick, after the network, and only in
 * whole steps. A part whose pose follows another body (a suspension head, a piston rod) then trails
 * that body and moves in stairs. A source computes the number from what the client draws this frame
 * instead. Return {@link Float#NaN} to fall back to the blockstate property of the same name.
 */
public final class KodelLiveValues {

    @FunctionalInterface
    public interface Source {
        /** {@code local} is a scratch position: read it, do not keep it. */
        float value(long kontraId, BlockPos local, BlockState state);
    }

    private static final Map<String, Source> SOURCES = new ConcurrentHashMap<>();

    private KodelLiveValues() {}

    /** One source per name; a second registration replaces the first. */
    public static void register(String name, Source source) {
        if (name == null || name.isEmpty() || source == null) throw new IllegalArgumentException("live value needs a name and a source");
        SOURCES.put(name, source);
    }

    static boolean any() { return !SOURCES.isEmpty(); }

    static float get(String name, long kontraId, BlockPos local, BlockState state) {
        Source source = SOURCES.get(name);
        if (source == null) return Float.NaN;
        try {
            return source.value(kontraId, local, state);
        } catch (RuntimeException broke) {
            // a broken source must say so, once, and the part falls back to its blockstate pose
            if (FAILED.add(name))
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[Kodel] live value '{}' failed, parts posed by it fall back to the blockstate", name, broke);
            return Float.NaN;
        }
    }

    private static final java.util.Set<String> FAILED = ConcurrentHashMap.newKeySet();
}
