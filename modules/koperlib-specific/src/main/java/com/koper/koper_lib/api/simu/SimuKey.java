package com.koper.koper_lib.api.simu;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * Where a simulated block is: in the world ({@code body == WORLD}) or in a physics body's grid at a
 * local position. A pipe on a ship and a pipe on the ground are the same kind of node this way.
 * Two longs, no BlockPos kept, cheap as a map key.
 */
public record SimuKey(long body, long pos) {
    public static final long WORLD = -1;

    public static SimuKey world(BlockPos pos) { return new SimuKey(WORLD, pos.asLong()); }
    public static SimuKey of(long body, BlockPos pos) { return new SimuKey(body < 0 ? WORLD : body, pos.asLong()); }

    public boolean inWorld() { return body == WORLD; }
    public BlockPos blockPos() { return BlockPos.of(pos); }
    public int y() { return BlockPos.getY(pos); }
    /** Neighbour in the same body (or the world). Never crosses from a body into the world. */
    public SimuKey relative(Direction direction) { return new SimuKey(body, BlockPos.offset(pos, direction)); }

    @Override
    public String toString() {
        return (inWorld() ? "world" : "body " + body) + " " + blockPos().toShortString();
    }
}
