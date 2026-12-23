package com.koper.koper_lib.physics;

import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

// the air an envelope holds: hull air turned upside down. warm air rises and leaves sideways or up,
// never down, so a cup hanging mouth down keeps it and a roof with a hole in the top does not.
// outside air is flooded in from the box edge moving sideways and DOWN (the reverse of every way out),
// what it cannot reach is held. the open cells right under held air are the mouths, where a fire
// below breathes into it.
//
// decided with the body standing upright, in its own cells. it only finds the space; how warm it
// is and what it lifts belongs to whoever uses it (a mod's burners, a pusher).
public final class KhysHotAir {

    private KhysHotAir() {}

    // same budget as hull air: a giant pays for a flood fill on every change
    public static final int MAX_BOX_CELLS = KhysHullAir.MAX_BOX_CELLS;

    /** Held cells and mouths, local block positions of the body. */
    public record Envelope(List<BlockPos> cells, List<BlockPos> mouths) {
        public static final Envelope NONE = new Envelope(List.of(), List.of());
        public boolean isEmpty() { return cells.isEmpty(); }
    }

    /** NONE when nothing is held or the body's box is past {@link #MAX_BOX_CELLS}. */
    public static Envelope find(Collection<BlockPos> blocks) {
        if (blocks.size() < 5) return Envelope.NONE;   // five blocks is the smallest cup there is
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (BlockPos p : blocks) {
            minX = Math.min(minX, p.getX()); maxX = Math.max(maxX, p.getX());
            minY = Math.min(minY, p.getY()); maxY = Math.max(maxY, p.getY());
            minZ = Math.min(minZ, p.getZ()); maxZ = Math.max(maxZ, p.getZ());
        }
        int sx = maxX - minX + 3, sy = maxY - minY + 3, sz = maxZ - minZ + 3;
        if ((long) sx * sy * sz > MAX_BOX_CELLS) return Envelope.NONE;
        // 0 empty, 1 block, 2 outside air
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
                    grid[at] = 2;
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
            if (y > 0 && grid[at - layer] == 0) { grid[at - layer] = 2; queue[tail++] = at - layer; }
        }
        List<BlockPos> cells = new ArrayList<>(), mouths = new ArrayList<>();
        for (int at = 0; at < grid.length; at++) {
            boolean cell = grid[at] == 0;
            boolean mouth = grid[at] == 2 && at + layer < grid.length && grid[at + layer] == 0;
            if (!cell && !mouth) continue;
            BlockPos local = new BlockPos(at % sx + minX - 1, at / layer + minY - 1, at / sx % sz + minZ - 1);
            (cell ? cells : mouths).add(local);
        }
        return cells.isEmpty() ? Envelope.NONE : new Envelope(List.copyOf(cells), List.copyOf(mouths));
    }

    private static int index(int x, int y, int z, int sx, int sz) {
        return (y * sz + z) * sx + x;
    }
}
