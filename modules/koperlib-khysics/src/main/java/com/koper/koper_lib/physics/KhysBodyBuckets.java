package com.koper.koper_lib.physics;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.server.level.ServerLevel;

/**
 * Which server bodies can reach a point: 8-block buckets of bounding spheres, rebuilt the first time a
 * server tick asks and whenever the body count changes. Every entity asked every body for its collision,
 * its ride clamp and the blocks it stands in, once per tick: entities x bodies, most of the tick with 10k
 * jenga pieces and a few dozen mobs.
 *
 * <p>Poses are the ones cached at the end of the previous tick, which is what the entity passes read
 * anyway; a sphere is grown by a margin for what moves during the tick. A body teleported mid-tick is
 * found from the next tick. Holds ids only, callers read the live entry and do their own exact test.
 * Server thread only; any other thread gets every body.
 */
public final class KhysBodyBuckets {
    // 8 blocks: a 3-block piece lands in 8 buckets, at 4 it was 27 and the rebuild cost 5 ms a tick
    private static final int SHIFT = 3;
    private static final float MARGIN = 1.5f;
    // a sphere wider than this is cheaper to check every time than to file in thousands of buckets
    private static final float WIDE_RADIUS = 24f;
    // a query box over this many buckets a side walks every body instead
    private static final int MAX_SPAN = 6;

    private static Long2ObjectOpenHashMap<LongArrayList> buckets = new Long2ObjectOpenHashMap<>();
    private static LongArrayList wide = new LongArrayList();
    private static long builtTick = Long.MIN_VALUE;
    private static int builtSize = -1;
    private static Thread builtOn;
    private static final LongOpenHashSet SEEN = new LongOpenHashSet();
    private static int depth;

    private KhysBodyBuckets() {}

    public interface Visit { boolean body(long id, KontraEntry entry); }

    /**
     * Visits every body whose sphere may come within {@code reach} of the point, until {@code visit}
     * answers false. Visits a body at most once.
     */
    public static void forEachNear(ServerLevel level, double x, double y, double z, double reach, Visit visit) {
        var all = KoperPhys.all();
        if (all.isEmpty()) return;
        Thread here = Thread.currentThread();
        if (here != level.getServer().getRunningThread()) { walkAll(all, visit); return; }
        long tick = level.getServer().getTickCount();
        if (tick != builtTick || all.size() != builtSize || builtOn != here) rebuild(all, tick, here);
        int x0 = (int) Math.floor(x - reach) >> SHIFT, x1 = (int) Math.floor(x + reach) >> SHIFT;
        int y0 = (int) Math.floor(y - reach) >> SHIFT, y1 = (int) Math.floor(y + reach) >> SHIFT;
        int z0 = (int) Math.floor(z - reach) >> SHIFT, z1 = (int) Math.floor(z + reach) >> SHIFT;
        if (x1 - x0 >= MAX_SPAN || y1 - y0 >= MAX_SPAN || z1 - z0 >= MAX_SPAN) { walkAll(all, visit); return; }
        LongOpenHashSet seen = depth == 0 ? SEEN : new LongOpenHashSet();
        seen.clear();
        depth++;
        try {
            for (int i = 0; i < wide.size(); i++) {
                long id = wide.getLong(i);
                if (!seen.add(id)) continue;
                KontraEntry entry = all.get(id);
                if (entry != null && !visit.body(id, entry)) return;
            }
            for (int bx = x0; bx <= x1; bx++)
                for (int by = y0; by <= y1; by++)
                    for (int bz = z0; bz <= z1; bz++) {
                        LongArrayList ids = buckets.get(key(bx, by, bz));
                        if (ids == null) continue;
                        for (int i = 0; i < ids.size(); i++) {
                            long id = ids.getLong(i);
                            if (!seen.add(id)) continue;
                            KontraEntry entry = all.get(id);
                            if (entry != null && !visit.body(id, entry)) return;
                        }
                    }
        } finally {
            depth--;
        }
    }

    private static void walkAll(java.util.Map<Long, KontraEntry> all, Visit visit) {
        for (var e : all.entrySet()) if (!visit.body(e.getKey(), e.getValue())) return;
    }

    private static void rebuild(java.util.Map<Long, KontraEntry> all, long tick, Thread thread) {
        var nextBuckets = new Long2ObjectOpenHashMap<LongArrayList>();
        var nextWide = new LongArrayList();
        for (var e : all.entrySet()) {
            long id = e.getKey();
            float[] p = KoperPhys.getCachedPos(id);
            float r = e.getValue().cachedRadius + MARGIN;
            if (p == null || !(r < WIDE_RADIUS)) { nextWide.add(id); continue; }
            int x0 = (int) Math.floor(p[0] - r) >> SHIFT, x1 = (int) Math.floor(p[0] + r) >> SHIFT;
            int y0 = (int) Math.floor(p[1] - r) >> SHIFT, y1 = (int) Math.floor(p[1] + r) >> SHIFT;
            int z0 = (int) Math.floor(p[2] - r) >> SHIFT, z1 = (int) Math.floor(p[2] + r) >> SHIFT;
            for (int x = x0; x <= x1; x++)
                for (int y = y0; y <= y1; y++)
                    for (int z = z0; z <= z1; z++)
                        nextBuckets.computeIfAbsent(key(x, y, z), unused -> new LongArrayList(4)).add(id);
        }
        buckets = nextBuckets;
        wide = nextWide;
        builtTick = tick;
        builtSize = all.size();
        builtOn = thread;
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFF) << 42) | ((long) (y & 0xFFFFF) << 22) | (z & 0x3FFFFF);
    }
}
