package com.koper.koper_lib.physics;

import com.koper.koper_lib.physics.query.KontraRay;
import com.koper.koper_lib.physics.scope.KhysScope;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.block.Fallable;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * A falling block (sand, gravel, an anvil) that comes to rest on a body becomes a block of that body.
 * Vanilla lands it in the world cell under it, which next to a body is a projected cell it cannot
 * replace, so it popped into an item instead.
 */
public final class KontraLanding {
    private KontraLanding() {}

    public enum Result { NOT_ON_BODY, LANDED, BLOCKED }

    public static Result land(ServerLevel level, FallingBlockEntity entity, BlockState state) {
        Vec3 from = entity.position().add(0, 0.5, 0);
        KontraRay.Hit hit = KontraRay.clip(level, from, entity.position().add(0, -0.25, 0));
        if (hit == null) return Result.NOT_ON_BODY;
        // real ground between the block and the body: the world gets it
        BlockPos under = BlockPos.containing(entity.getX(), entity.getY() - 0.05, entity.getZ());
        if (!KoperPhys.realBlockState(level, under).getCollisionShape(level, under).isEmpty()
                && under.getY() + 1.0 > hit.getLocation().y) return Result.NOT_ON_BODY;
        KontraEntry data = KoperPhys.all().get(hit.kontraId());
        float[] rot = KoperPhys.getCachedRot(hit.kontraId());
        if (data == null || rot == null) return Result.NOT_ON_BODY;
        KontraGrid grid = data.grid(hit.kontraId());
        BlockPos local = hit.local().relative(hit.gridHit().getDirection());
        if (data.blocks.containsKey(local)) return Result.BLOCKED;
        BlockPos gridPos = grid.toGrid(local);
        BlockState gridState = KoperPhys.stateToGrid(state, rot);
        boolean placed;
        try (var placement = KhysScope.GRID_PLACEMENT.enter()) {
            placed = KontraGridContext.call(grid, () -> level.setBlockAndUpdate(gridPos, gridState));
        }
        if (!placed) return Result.BLOCKED;
        if (state.getBlock() instanceof Fallable fallable)
            KontraGridContext.run(grid, () -> fallable.onLand(level, gridPos, gridState,
                net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), entity));
        return Result.LANDED;
    }
}
