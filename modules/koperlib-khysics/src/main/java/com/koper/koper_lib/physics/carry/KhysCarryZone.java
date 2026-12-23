package com.koper.koper_lib.physics.carry;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The space that belongs to one body, in the body's own frame. An entity that rides the body and is
 * inside this space keeps riding at any body speed; leaving it ends the ride.
 *
 * <p>The zone follows the shape of the body instead of a box: the body is cut into bricks of
 * {@value #BRICK} blocks, a brick is in the zone when it holds a block of the body or lies within one
 * brick sideways, one below or {@value #UP} above one. An L-shaped hull has no zone over its empty
 * corner, a cabin's inside and the air above a deck are covered.
 */
public final class KhysCarryZone {

    public static final int BRICK = 2;
    private static final int SIDE = 1, DOWN = 1, UP = 2;

    // keyed by the offsets array itself: a body edit replaces the array, so a stale zone is never found
    private static final Map<float[], KhysCarryZone> CACHE = Collections.synchronizedMap(new WeakHashMap<>());

    private final LongOpenHashSet bricks = new LongOpenHashSet();
    // offsets are block centres relative to the body origin, which need not sit on a block corner
    private final double gx, gy, gz;

    private KhysCarryZone(float[] offsets) {
        if (offsets.length == 0) { gx = gy = gz = 0; return; }
        gx = frac(offsets[0] - 0.5); gy = frac(offsets[1] - 0.5); gz = frac(offsets[2] - 0.5);
        LongOpenHashSet solid = new LongOpenHashSet();
        for (int i = 0; i + 2 < offsets.length; i += 3) {
            int cx = (int) Math.round(offsets[i] - 0.5 - gx);
            int cy = (int) Math.round(offsets[i + 1] - 0.5 - gy);
            int cz = (int) Math.round(offsets[i + 2] - 0.5 - gz);
            solid.add(key(Math.floorDiv(cx, BRICK), Math.floorDiv(cy, BRICK), Math.floorDiv(cz, BRICK)));
        }
        var it = solid.iterator();
        while (it.hasNext()) {
            long k = it.nextLong();
            int bx = x(k), by = y(k), bz = z(k);
            for (int dx = -SIDE; dx <= SIDE; dx++)
                for (int dz = -SIDE; dz <= SIDE; dz++)
                    for (int dy = -DOWN; dy <= UP; dy++) bricks.add(key(bx + dx, by + dy, bz + dz));
        }
    }

    /** Zone for a body's flat [x,y,z,...] block offsets, built once per offsets array. */
    public static KhysCarryZone of(float[] offsets) {
        if (offsets == null) return null;
        synchronized (CACHE) {
            return CACHE.computeIfAbsent(offsets, KhysCarryZone::new);
        }
    }

    /** Whether a point in body space is inside the zone. */
    public boolean contains(double lx, double ly, double lz) {
        if (!Double.isFinite(lx) || !Double.isFinite(ly) || !Double.isFinite(lz)) return false;
        int cx = (int) Math.floor(lx - gx), cy = (int) Math.floor(ly - gy), cz = (int) Math.floor(lz - gz);
        return bricks.contains(key(Math.floorDiv(cx, BRICK), Math.floorDiv(cy, BRICK), Math.floorDiv(cz, BRICK)));
    }

    public int brickCount() { return bricks.size(); }

    private static double frac(double v) { return v - Math.floor(v); }

    // 21 bits per axis is ±1M bricks, far past the 1000-block grid slot
    private static long key(int x, int y, int z) {
        return ((long) (x & 0x1FFFFF) << 42) | ((long) (y & 0x1FFFFF) << 21) | (z & 0x1FFFFF);
    }
    private static int x(long k) { return (int) (k << 1 >> 43); }
    private static int y(long k) { return (int) (k << 22 >> 43); }
    private static int z(long k) { return (int) (k << 43 >> 43); }
}
