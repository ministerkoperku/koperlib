package com.koper.koper_lib.kender;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Which client bodies can hold a world point: 4-block buckets of bounding spheres, rebuilt once per
 * client tick and whenever a body is added, replaced or removed. Point lookups (an entity's fluid check,
 * the block an entity stands in) used to walk every body, once per entity per tick; with 10k jenga pieces
 * and a field of mobs that was most of the frame.
 *
 * <p>A body sits in every bucket its sphere touches, grown by how far it moved since the previous tick
 * plus a margin, so the previous pose, the current one and the render lerp between them are all covered.
 * Bodies too big for that go in a list every query checks. Rebuilt only on the client thread; any other
 * thread gets every body, as before.
 */
final class KenderBodyBuckets {
    // 4 blocks: a field of jenga towers holds ~300 pieces per 16-block bucket and every entity collision
    // cell walked all of them
    private static final int SHIFT = 2;
    private static final float MARGIN = 1f;
    // a sphere wider than this is cheaper to check every time than to file in thousands of buckets
    private static final float WIDE_RADIUS = 24f;

    private record Snapshot(Long2ObjectOpenHashMap<List<KenderClientState.KontraRenderData>> buckets,
                            List<KenderClientState.KontraRenderData> wide,
                            List<KenderClientState.KontraRenderData> fluid) {}

    private static volatile Snapshot current;
    private static volatile boolean dirty = true;

    private KenderBodyBuckets() {}

    static void invalidate() { dirty = true; }

    /** Bodies that may hold the point. Treat as read only. */
    static Collection<KenderClientState.KontraRenderData> near(double x, double y, double z) {
        Snapshot s = snapshot();
        if (s == null) return KenderClientState.all();
        var bucket = s.buckets.get(key((int) Math.floor(x) >> SHIFT, (int) Math.floor(y) >> SHIFT, (int) Math.floor(z) >> SHIFT));
        if (s.wide.isEmpty()) return bucket != null ? bucket : List.of();
        if (bucket == null) return s.wide;
        var both = new ArrayList<KenderClientState.KontraRenderData>(bucket.size() + s.wide.size());
        both.addAll(bucket);
        both.addAll(s.wide);
        return both;
    }

    /** Bodies holding any fluid. Treat as read only. */
    static Collection<KenderClientState.KontraRenderData> withFluid() {
        Snapshot s = snapshot();
        return s == null ? KenderClientState.all() : s.fluid;
    }

    private static Snapshot snapshot() {
        Snapshot s = current;
        if (s != null && !dirty) return s;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !mc.isSameThread()) return s == null || dirty ? null : s;
        dirty = false;
        current = s = build();
        return s;
    }

    private static Snapshot build() {
        var buckets = new Long2ObjectOpenHashMap<List<KenderClientState.KontraRenderData>>();
        var wide = new ArrayList<KenderClientState.KontraRenderData>();
        var fluid = new ArrayList<KenderClientState.KontraRenderData>();
        for (var k : KenderClientState.all()) {
            if (k.states != null && com.koper.koper_lib.physics.KhysBodyFluids.holdsFluid(k.states, java.util.Arrays.asList(k.states)))
                fluid.add(k);
            float[] p = k.currPos;
            if (p == null) { wide.add(k); continue; }
            float r = KenderClientState.radiusOf(k.id) + MARGIN;
            float[] q = k.prevPos;
            if (q != null) {
                float dx = p[0] - q[0], dy = p[1] - q[1], dz = p[2] - q[2];
                r += (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            }
            if (!(r < WIDE_RADIUS)) { wide.add(k); continue; }
            int x0 = (int) Math.floor(p[0] - r) >> SHIFT, x1 = (int) Math.floor(p[0] + r) >> SHIFT;
            int y0 = (int) Math.floor(p[1] - r) >> SHIFT, y1 = (int) Math.floor(p[1] + r) >> SHIFT;
            int z0 = (int) Math.floor(p[2] - r) >> SHIFT, z1 = (int) Math.floor(p[2] + r) >> SHIFT;
            for (int x = x0; x <= x1; x++)
                for (int y = y0; y <= y1; y++)
                    for (int z = z0; z <= z1; z++)
                        buckets.computeIfAbsent(key(x, y, z), unused -> new ArrayList<>(4)).add(k);
        }
        return new Snapshot(buckets, wide, fluid);
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFF) << 42) | ((long) (y & 0xFFFFF) << 22) | (z & 0x3FFFFF);
    }
}
