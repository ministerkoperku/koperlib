package com.koper.koper_lib.kodel;

import net.minecraft.client.Minecraft;

/// Seconds for client-side model animation that stand still while the game is paused. Every animated
/// model reads this one clock, so blocks, blocks on a moving build, held items and armour all stop
/// together on the pause screen and pick up where they were.
public final class KodelClock {
    private static double seconds;
    private static long lastNanos;

    private KodelClock() {}

    public static synchronized double seconds() {
        long now = System.nanoTime();
        Minecraft mc = Minecraft.getInstance();
        if (lastNanos != 0 && (mc == null || !mc.isPaused())) seconds += (now - lastNanos) / 1.0e9;
        lastNanos = now;
        return seconds;
    }
}
