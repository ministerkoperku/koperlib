package com.koper.koper_lib.api.simu;

import net.minecraft.nbt.CompoundTag;

import java.util.HashMap;
import java.util.Map;

/**
 * Saves {@link SimuKey} amounts as three parallel long arrays: compact, and no tag per node.
 * Pair with {@code amounts()} / {@code restore()} of a network and {@code KoperSafeNbt} for the file.
 */
public final class SimuNbt {
    private static final int VERSION = 1;

    private SimuNbt() {}

    public static CompoundTag write(Map<SimuKey, Double> amounts) {
        int n = amounts.size();
        long[] bodies = new long[n], poses = new long[n], values = new long[n];
        int i = 0;
        for (var e : amounts.entrySet()) {
            bodies[i] = e.getKey().body();
            poses[i] = e.getKey().pos();
            values[i] = Double.doubleToRawLongBits(e.getValue());
            i++;
        }
        CompoundTag tag = new CompoundTag();
        tag.putInt("v", VERSION);
        tag.putLongArray("body", bodies);
        tag.putLongArray("pos", poses);
        tag.putLongArray("amount", values);
        return tag;
    }

    /** Empty on a missing, newer or damaged tag: losing the contents of some pipes beats a crash. */
    public static Map<SimuKey, Double> read(CompoundTag tag) {
        Map<SimuKey, Double> out = new HashMap<>();
        if (tag == null || tag.getIntOr("v", 0) != VERSION) return out;
        long[] bodies = tag.getLongArray("body").orElse(new long[0]);
        long[] poses = tag.getLongArray("pos").orElse(new long[0]);
        long[] values = tag.getLongArray("amount").orElse(new long[0]);
        if (bodies.length != poses.length || poses.length != values.length) return out;
        for (int i = 0; i < bodies.length; i++) {
            double a = Double.longBitsToDouble(values[i]);
            if (a > 0 && Double.isFinite(a)) out.put(new SimuKey(bodies[i], poses[i]), a);
        }
        return out;
    }
}
