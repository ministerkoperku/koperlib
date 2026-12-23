package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperPerWorld;
import com.koper.koper_lib.panama.KoperPhysBridge;
import net.minecraft.core.BlockPos;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// The air a hull holds. Only blocks displaced water, so a boat was a pile of planks: walls added
// weight and no lift, and nothing but solid wood floated. Here the empty cells that water cannot
// reach from below or from the side count as air, and the engine lets them push up like blocks that
// weigh nothing (world.rs hull_air_water).
//
// "Cannot reach" is decided with the body standing upright: water starts everywhere outside and
// moves sideways and up, never down. A tub keeps its inside, a hull with a hole in the bottom does
// not, and neither does anything above the rim. The open cells right above the air are the mouths;
// once those go under, the engine floods the hull. Air with no mouth is sealed and never floods.
public final class KhysHullAir {

    private KhysHullAir() {}

    // box of the body, one cell of margin included. past this the flood fill is skipped: it runs on
    // every block change and a giant would pay for it in milliseconds per click
    static final int MAX_BOX_CELLS = 400_000;
    private static final Set<Long> TOO_BIG = KoperPerWorld.all(ConcurrentHashMap.newKeySet());

    private static volatile float cellVolume = 1.0f;

    /**
     * Water one cell of hull air displaces, in the mass units of the weight book. 1.0 suits vanilla
     * weights, where a block of water is about one. A pack with heavier blocks sets what a full block
     * of water weighs on its own scale: its wood's mass divided by its wood's density.
     */
    public static void cellVolume(float volume) {
        if (!(volume >= 0f) || !Float.isFinite(volume)) throw new IllegalArgumentException("bad hull air volume: " + volume);
        cellVolume = volume;
    }

    public static float cellVolume() { return cellVolume; }

    /** Air cells and their mouths as body offsets, 3 floats each. */
    public record Air(float[] cells, float[] mouths) {
        public static final Air NONE = new Air(new float[0], new float[0]);
    }

    public static void push(long kontraId, KontraEntry data) {
        Scan scan = scan(kontraId, data.blocks.keySet());
        Air air = scan == null ? Air.NONE : air(scan, data.blocks.keySet(), data.blockOffsets::get);
        KoperPhysBridge.setHullAir(data.worldHandle(), kontraId, cellVolume, air.cells(), air.mouths());
        KhysDryHull.serverPush(kontraId, data, scan);
    }

    // the flood fill, once per block change: 0 empty, 1 block, 2 open to the water. the box has one
    // cell of margin on every side, so (x, y, z) in the grid is (x + minX - 1, ...) in local keys
    public static final class Scan {
        final byte[] grid;
        final int sx, sy, sz, minX, minY, minZ;

        Scan(byte[] grid, int sx, int sy, int sz, int minX, int minY, int minZ) {
            this.grid = grid; this.sx = sx; this.sy = sy; this.sz = sz; this.minX = minX; this.minY = minY; this.minZ = minZ;
        }

        int layer() { return sx * sz; }

        int at(int localX, int localY, int localZ) {
            int x = localX - minX + 1, y = localY - minY + 1, z = localZ - minZ + 1;
            if (x < 0 || y < 0 || z < 0 || x >= sx || y >= sy || z >= sz) return -1;
            return index(x, y, z, sx, sz);
        }

        int localX(int at) { return at % sx + minX - 1; }
        int localY(int at) { return at / layer() + minY - 1; }
        int localZ(int at) { return at / sx % sz + minZ - 1; }

        boolean mouthAt(int at) { return grid[at] == 2 && at >= layer() && grid[at - layer()] == 0; }
    }

    static Air find(long kontraId, java.util.Collection<BlockPos> blocks,
                    java.util.function.Function<BlockPos, float[]> offsets) {
        Scan scan = scan(kontraId, blocks);
        return scan == null ? Air.NONE : air(scan, blocks, offsets);
    }

    // null = nothing can hold air here (too few blocks, or past the box limit)
    public static Scan scan(long kontraId, java.util.Collection<BlockPos> blocks) {
        if (blocks.size() < 5) return null;   // five blocks is the smallest cup there is
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (BlockPos p : blocks) {
            minX = Math.min(minX, p.getX()); maxX = Math.max(maxX, p.getX());
            minY = Math.min(minY, p.getY()); maxY = Math.max(maxY, p.getY());
            minZ = Math.min(minZ, p.getZ()); maxZ = Math.max(maxZ, p.getZ());
        }
        int sx = maxX - minX + 3, sy = maxY - minY + 3, sz = maxZ - minZ + 3;
        if ((long) sx * sy * sz > MAX_BOX_CELLS) {
            if (TOO_BIG.add(kontraId))
                com.koper.koper_lib.coremod.KoperCore.LOGGER.warn(
                    "[Khysics] hull air does not work for body {}: its box of {}x{}x{} cells is past the limit of {}, only its blocks displace water",
                    kontraId, sx - 2, sy - 2, sz - 2, MAX_BOX_CELLS);
            return null;
        }
        TOO_BIG.remove(kontraId);
        byte[] grid = new byte[sx * sy * sz];
        for (BlockPos p : blocks)
            grid[index(p.getX() - minX + 1, p.getY() - minY + 1, p.getZ() - minZ + 1, sx, sz)] = 1;
        int[] queue = new int[grid.length];
        int head = 0, tail = 0;
        for (int y = 0; y < sy; y++)
            for (int z = 0; z < sz; z++)
                for (int x = 0; x < sx; x++) {
                    if (y != 0 && y != sy - 1 && z != 0 && z != sz - 1 && x != 0 && x != sx - 1) continue;
                    int at = index(x, y, z, sx, sz);
                    grid[at] = 2;   // the margin holds no block
                    queue[tail++] = at;
                }
        int layer = sx * sz;
        while (head < tail) {
            int at = queue[head++];
            int x = at % sx, z = at / sx % sz, y = at / layer;
            if (x > 0 && grid[at - 1] == 0) { grid[at - 1] = 2; queue[tail++] = at - 1; }
            if (x < sx - 1 && grid[at + 1] == 0) { grid[at + 1] = 2; queue[tail++] = at + 1; }
            if (z > 0 && grid[at - sx] == 0) { grid[at - sx] = 2; queue[tail++] = at - sx; }
            if (z < sz - 1 && grid[at + sx] == 0) { grid[at + sx] = 2; queue[tail++] = at + sx; }
            if (y < sy - 1 && grid[at + layer] == 0) { grid[at + layer] = 2; queue[tail++] = at + layer; }
        }
        return new Scan(grid, sx, sy, sz, minX, minY, minZ);
    }

    static Air air(Scan scan, java.util.Collection<BlockPos> blocks,
                   java.util.function.Function<BlockPos, float[]> offsets) {
        byte[] grid = scan.grid;
        int cells = 0, mouths = 0;
        for (int at = 0; at < grid.length; at++) {
            if (grid[at] == 0) cells++;
            else if (scan.mouthAt(at)) mouths++;
        }
        if (cells == 0) return Air.NONE;
        // block offsets are the local cell plus one shift for the whole body
        BlockPos first = blocks.iterator().next();
        float[] ref = offsets.apply(first);
        float dx = ref == null ? 0f : ref[0] - first.getX(), dy = ref == null ? 0f : ref[1] - first.getY(),
            dz = ref == null ? 0f : ref[2] - first.getZ();
        float[] cellOut = new float[cells * 3], mouthOut = new float[mouths * 3];
        int c = 0, m = 0;
        for (int at = 0; at < grid.length; at++) {
            boolean cell = grid[at] == 0;
            if (!cell && !scan.mouthAt(at)) continue;
            float x = scan.localX(at) + dx, y = scan.localY(at) + dy, z = scan.localZ(at) + dz;
            if (cell) { cellOut[c++] = x; cellOut[c++] = y; cellOut[c++] = z; }
            else { mouthOut[m++] = x; mouthOut[m++] = y; mouthOut[m++] = z; }
        }
        return new Air(cellOut, mouthOut);
    }

    static int index(int x, int y, int z, int sx, int sz) {
        return (y * sz + z) * sx + x;
    }
}
