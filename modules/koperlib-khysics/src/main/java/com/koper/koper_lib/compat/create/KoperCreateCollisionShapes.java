package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.physics.KontraSolidBook;
import com.koper.koper_lib.physics.KoperPhys;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.List;
import java.util.Map;

public final class KoperCreateCollisionShapes {
    private static final net.minecraft.resources.Identifier CONTROLLER =
        net.minecraft.resources.Identifier.parse("create:crushing_wheel_controller");

    private KoperCreateCollisionShapes() {}

    private static boolean dynamic(BlockState state) {
        return state != null && CONTROLLER.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
    }

    // Null keeps cached geometry; an empty shape deliberately lets this entity through.
    public static VoxelShape aligned(CollisionGetter getter, BlockPos pos, BlockState state, CollisionContext context) {
        if (!dynamic(state) || !(getter instanceof Level level)) return null;
        long body = KontraSolidBook.ownerAt(level, pos);
        if (level instanceof ServerLevel) {
            var entry = KoperPhys.all().get(body);
            BlockPos local = entry == null ? null : entry.logicOwner(pos.asLong());
            if (local == null) throw missingBody(body);
            return shape(level, entry.blocks, entry.blockEntities,
                entry.grid(body).anchor(), local, state, context);
        }
        return Client.aligned(level, body, pos, state, context);
    }

    public static List<AABB> forBody(Entity entity, long body, BlockPos local, BlockState state) {
        if (!dynamic(state)) return null;
        VoxelShape shape;
        if (entity.level() instanceof ServerLevel) {
            var entry = KoperPhys.all().get(body);
            if (entry == null) throw missingBody(body);
            shape = shape(entity.level(), entry.blocks, entry.blockEntities, entry.grid(body).anchor(), local,
                state, CollisionContext.of(entity));
        } else shape = Client.forBody(entity, body, local, state);
        return shape.toAabbs();
    }

    private static VoxelShape shape(Level level, Map<BlockPos, BlockState> states,
            Map<BlockPos, BlockEntity> entities, BlockPos anchor, BlockPos local,
            BlockState state, CollisionContext context) {
        BlockGetter view = new BlockGetter() {
            @Override public BlockEntity getBlockEntity(BlockPos pos) { return entities.get(pos.subtract(anchor)); }
            @Override public BlockState getBlockState(BlockPos pos) { return states.getOrDefault(pos.subtract(anchor), Blocks.AIR.defaultBlockState()); }
            @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
            @Override public int getHeight() { return level.getHeight(); }
            @Override public int getMinY() { return level.getMinY(); }
        };
        return state.getCollisionShape(view, anchor.offset(local), context);
    }

    private static IllegalStateException missingBody(long body) {
        var failure = new IllegalStateException("Create collision has no body " + body);
        com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KhysicsCreate] Cannot resolve dynamic collision shape", failure);
        return failure;
    }

    @net.fabricmc.api.Environment(net.fabricmc.api.EnvType.CLIENT)
    private static final class Client {
        static VoxelShape aligned(Level level, long body, BlockPos pos, BlockState state, CollisionContext context) {
            var grid = com.koper.koper_lib.kender.KenderClientState.getById(body);
            if (grid == null) throw missingBody(body);
            BlockPos local = com.koper.koper_lib.kender.KenderClientState.localAtPoint(grid,
                pos.getX() + .5, pos.getY() + .5, pos.getZ() + .5, grid.currPos, grid.currRot);
            if (local == null) throw missingBody(body);
            return shape(level, grid.localMap, grid.blockEntities, grid.gridAnchor, local, state, context);
        }

        static VoxelShape forBody(Entity entity, long body, BlockPos local, BlockState state) {
            var grid = com.koper.koper_lib.kender.KenderClientState.getById(body);
            if (grid == null) throw missingBody(body);
            return shape(entity.level(), grid.localMap, grid.blockEntities, grid.gridAnchor, local,
                state, CollisionContext.of(entity));
        }
    }
}
