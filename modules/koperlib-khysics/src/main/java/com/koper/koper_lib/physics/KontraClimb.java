package com.koper.koper_lib.physics;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

// which kontra block sits in a world cell, for climbing. the server has its physical index; the client
// copy lives in client-only classes, so KoperKhysicsClient installs that half
public final class KontraClimb {
    public static volatile java.util.function.Function<BlockPos, BlockState> CLIENT = null;
    public static volatile java.util.function.Function<Vec3, BlockState> CLIENT_POINT = null;

    private KontraClimb() {}

    /** The climbable block an entity with its feet here holds on to, null when there is none. */
    public static BlockState climbableAt(Level level, Vec3 feet, BlockPos feetCell) {
        // the feet themselves first: by the cell alone a ladder on a rocking deck let go for a tick now and then
        var point = CLIENT_POINT;
        BlockState state = level.isClientSide() && point != null ? point.apply(feet.add(0, 1.0e-3, 0)) : null;
        if (state != null && state.is(BlockTags.CLIMBABLE)) return state;
        state = stateAt(level, feetCell);
        return state != null && state.is(BlockTags.CLIMBABLE) ? state : null;
    }

    public static BlockState stateAt(Level level, BlockPos worldPos) {
        if (level instanceof ServerLevel server) return KoperPhys.getBlockStateAt(server, worldPos);
        var client = CLIENT;
        return client != null ? client.apply(worldPos) : null;
    }
}
