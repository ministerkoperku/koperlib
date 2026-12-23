package com.koper.koper_lib.api.simu.core;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.Arrays;

/**
 * A quantity spread over block cells without edges: gas, smoke, heat in air. Only cells that hold
 * something exist. Each tick every pair of open neighbours exchanges {@code rate * difference}; the
 * exchange conserves the total. On top of that each cell decays by {@code decay} and loses
 * {@code sink(pos)} (an open sky, a vent), and amounts under {@code epsilon} vanish. In open air a
 * thin cloud therefore also fades at its edge; in a closed room the total stays exact.
 *
 * <p>Positions are {@code BlockPos.asLong()} longs (same bit layout), so Minecraft code passes
 * {@code pos.asLong()} and this class stays free of Minecraft.
 */
public final class SimuField {
    /** May a cell hold the quantity? Called once per new cell; cache-friendly callers answer fast. */
    @FunctionalInterface public interface Open { boolean open(long pos); }
    /** Fraction per tick leaving the world at a cell (0 = none). */
    @FunctionalInterface public interface Sink { double sink(long pos); }

    private static final int Y_BITS = 12, H_BITS = 26;
    private static final int Z_SHIFT = Y_BITS, X_SHIFT = Y_BITS + H_BITS;
    private static final long Y_MASK = (1L << Y_BITS) - 1, H_MASK = (1L << H_BITS) - 1;

    public static long pack(int x, int y, int z) {
        return ((x & H_MASK) << X_SHIFT) | ((z & H_MASK) << Z_SHIFT) | (y & Y_MASK);
    }
    public static int x(long p) { return (int) (p << (64 - X_SHIFT - H_BITS) >> (64 - H_BITS)); }
    public static int y(long p) { return (int) (p << (64 - Y_BITS) >> (64 - Y_BITS)); }
    public static int z(long p) { return (int) (p << (64 - Z_SHIFT - H_BITS) >> (64 - H_BITS)); }

    private final Open open;
    private Sink sink = p -> 0;
    private double rate = 0.12;      // per pair per tick; stable while 6 * rate < 1
    private double decay = 0;
    private double epsilon = 1e-4;
    private int maxCells = 65_536;

    private final Long2IntOpenHashMap index = new Long2IntOpenHashMap();
    private final LongOpenHashSet walls = new LongOpenHashSet();
    private long[] pos = new long[256];
    private double[] amount = new double[256];
    private double[] delta = new double[256];
    private int cells;
    private double vanished;

    public SimuField(Open open) {
        this.open = open;
        index.defaultReturnValue(-1);
    }

    public SimuField rate(double perPair) {
        if (!(perPair >= 0 && perPair * 6 < 1)) throw new IllegalArgumentException("rate must be in [0, 1/6): " + perPair);
        rate = perPair;
        return this;
    }
    public SimuField decay(double perTick) { decay = Double.isFinite(perTick) ? Math.max(0, Math.min(1, perTick)) : 0; return this; }
    public SimuField epsilon(double value) { epsilon = Math.max(0, value); return this; }
    public SimuField maxCells(int value) { maxCells = Math.max(1, value); return this; }
    public SimuField sink(Sink value) { sink = value == null ? p -> 0 : value; return this; }

    /** Adds (or with a negative value removes, down to 0) at a cell. False when the cell is closed or the field is full. */
    public boolean add(long p, double value) {
        if (!Double.isFinite(value)) return false; // a NaN would spread to every cell it touches, for good
        int i = cell(p, true);
        if (i < 0) return false;
        amount[i] = Math.max(0, amount[i] + value);
        return true;
    }

    public double get(long p) {
        int i = index.get(p);
        return i < 0 ? 0 : amount[i];
    }

    public int cellCount() { return cells; }
    public double total() { double t = 0; for (int i = 0; i < cells; i++) t += amount[i]; return t; }
    /** What decay, sinks and the epsilon cut took out since the start. */
    public double vanished() { return vanished; }

    /** A block changed: it is asked again whether it is open. A cell that closes loses its contents (returned). */
    public double invalidate(long p) {
        walls.remove(p);
        int i = index.get(p);
        if (i < 0 || open.open(p)) return 0;
        double held = amount[i];
        removeAt(i);
        walls.add(p);
        return held;
    }

    /** Drops every cell (and wall memo) in the chunk column, for unloads. Returns what they held. */
    public double dropChunk(int chunkX, int chunkZ) {
        double held = 0;
        for (int i = cells - 1; i >= 0; i--) {
            long p = pos[i];
            if (x(p) >> 4 == chunkX && z(p) >> 4 == chunkZ) { held += amount[i]; removeAt(i); }
        }
        walls.removeIf(p -> x(p) >> 4 == chunkX && z(p) >> 4 == chunkZ);
        return held;
    }

    /** The same key as Minecraft's {@code ChunkPos.pack(x, z)}, for {@link #dropChunks}. */
    public static long chunkKey(int chunkX, int chunkZ) {
        return (chunkX & 0xFFFFFFFFL) | ((chunkZ & 0xFFFFFFFFL) << 32);
    }

    /**
     * {@link #dropChunk} for many chunks in one pass over the cells. A player flying unloads dozens of
     * chunks a tick, and one pass each was cells times chunks.
     */
    public double dropChunks(it.unimi.dsi.fastutil.longs.LongSet chunks) {
        if (chunks.isEmpty()) return 0;
        double held = 0;
        for (int i = cells - 1; i >= 0; i--) {
            long p = pos[i];
            if (chunks.contains(chunkKey(x(p) >> 4, z(p) >> 4))) { held += amount[i]; removeAt(i); }
        }
        if (!walls.isEmpty()) walls.removeIf(p -> chunks.contains(chunkKey(x(p) >> 4, z(p) >> 4)));
        return held;
    }

    public void tick() {
        int n = cells;
        if (n == 0) return;
        Arrays.fill(delta, 0, n, 0);
        // each pair once: look only in +x, +y, +z, and toward missing neighbours (they may be created)
        for (int i = 0; i < n; i++) {
            long p = pos[i];
            int x = x(p), y = y(p), z = z(p);
            exchange(i, pack(x + 1, y, z), true);
            exchange(i, pack(x, y + 1, z), true);
            exchange(i, pack(x, y, z + 1), true);
            exchange(i, pack(x - 1, y, z), false);
            exchange(i, pack(x, y - 1, z), false);
            exchange(i, pack(x, y, z - 1), false);
        }
        // apply; new cells were appended after n and got their share in delta too
        for (int i = cells - 1; i >= 0; i--) {
            double a = amount[i] + delta[i];
            if (a < 0) a = 0;
            double s = sink.sink(pos[i]);
            double out = a * Math.min(1, decay + (s > 0 ? s : 0)); // NaN or negative from a mod's sink = no sink
            a -= out;
            vanished += out;
            if (a < epsilon) { vanished += a; removeAt(i); continue; }
            amount[i] = a;
        }
    }

    private void exchange(int i, long q, boolean positiveSide) {
        int j = index.get(q);
        if (j >= 0) {
            // existing pair: only the positive side counts it, so each pair runs once
            if (!positiveSide) return;
            double f = rate * (amount[i] - amount[j]);
            delta[i] -= f;
            delta[j] += f;
            return;
        }
        // an empty open neighbour always gets its share. if that leaves it under epsilon it vanishes at
        // the end of the tick (counted in vanished): a thin cloud evaporates at its edge. an earlier
        // "only if worth it" threshold left residues that could never reach a vent again and never slept
        double f = rate * amount[i];
        if (f <= 0) return;
        j = cell(q, true);
        if (j < 0) return;
        delta[i] -= f;
        delta[j] += f;
    }

    private int cell(long p, boolean create) {
        int i = index.get(p);
        if (i >= 0 || !create) return i;
        if (cells >= maxCells || walls.contains(p)) return -1;
        if (!open.open(p)) { walls.add(p); return -1; }
        if (cells == pos.length) {
            int cap = cells * 2;
            pos = Arrays.copyOf(pos, cap);
            amount = Arrays.copyOf(amount, cap);
            delta = Arrays.copyOf(delta, cap);
        }
        i = cells++;
        pos[i] = p;
        amount[i] = 0;
        delta[i] = 0;
        index.put(p, i);
        return i;
    }

    private void removeAt(int i) {
        index.remove(pos[i]);
        int last = --cells;
        if (i != last) {
            pos[i] = pos[last];
            amount[i] = amount[last];
            delta[i] = delta[last];
            index.put(pos[i], i);
        }
    }
}
