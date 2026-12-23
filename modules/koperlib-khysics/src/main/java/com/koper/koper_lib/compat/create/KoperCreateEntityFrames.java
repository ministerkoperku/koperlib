package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.physics.KontraEntityQuery;
import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KoperPhys;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

public final class KoperCreateEntityFrames {
    private KoperCreateEntityFrames() {}

    private static KontraGrid grid(Level level, BlockPos controller) {
        return level instanceof ServerLevel server ? KoperPhys.gridAtLogicalExact(server, controller) : null;
    }

    public static Vec3 position(Level level, BlockPos controller, Entity entity) {
        KontraGrid grid = grid(level, controller);
        if (grid == null) return entity.position();
        float[] center = KoperPhys.boundGridPointToWorld(grid,
            controller.getX() + .5, controller.getY() + .5, controller.getZ() + .5);
        float[] rotation = KoperPhys.cachedRot(grid.kontraId());
        if (center == null || rotation == null) throw missingPose(grid);
        var relative = new org.joml.Quaterniond(rotation[0], rotation[1], rotation[2], rotation[3]).normalize()
            .transformInverse(new org.joml.Vector3d(entity.getX() - center[0], entity.getY() - center[1], entity.getZ() - center[2]));
        return new Vec3(controller.getX() + .5 + relative.x,
            controller.getY() + .5 + relative.y, controller.getZ() + .5 + relative.z);
    }

    public static boolean intersects(Level level, BlockPos controller, AABB worldBox, AABB logicalBox) {
        KontraGrid grid = grid(level, controller);
        if (grid == null) return worldBox.intersects(logicalBox);
        var query = KontraEntityQuery.of((ServerLevel) level, grid, logicalBox);
        if (query == null) throw missingPose(grid);
        return query.intersects(worldBox);
    }

    public static Vec3 vector(Level level, BlockPos controller, Vec3 local) {
        KontraGrid grid = grid(level, controller);
        if (grid == null) return local;
        float[] world = KoperPhys.gridVectorToWorld(grid, local.x, local.y, local.z);
        if (world == null) throw missingPose(grid);
        return new Vec3(world[0], world[1], world[2]);
    }

    public static Vec3 point(Level level, BlockPos controller, double x, double y, double z) {
        KontraGrid grid = grid(level, controller);
        if (grid == null) return new Vec3(x, y, z);
        float[] world = KoperPhys.boundGridPointToWorld(grid, x, y, z);
        if (world == null) throw missingPose(grid);
        return new Vec3(world[0], world[1], world[2]);
    }

    public static Vec3 localVector(Level level, BlockPos controller, Vec3 world) {
        KontraGrid grid = grid(level, controller);
        if (grid == null) return world;
        float[] rotation = KoperPhys.cachedRot(grid.kontraId());
        if (rotation == null) throw missingPose(grid);
        var local = new org.joml.Quaterniond(rotation[0], rotation[1], rotation[2], rotation[3]).normalize()
            .transformInverse(new org.joml.Vector3d(world.x, world.y, world.z));
        return new Vec3(local.x, local.y, local.z);
    }

    private static IllegalStateException missingPose(KontraGrid grid) {
        var failure = new IllegalStateException("Create entity interaction has no pose for body " + grid.kontraId());
        com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KhysicsCreate] Cannot transform an entity interaction", failure);
        return failure;
    }
}
