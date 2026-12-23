package com.koper.koper_lib.physics;

import com.koper.koper_lib.physics.query.KontraRay;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * "This entity is inside that block" for bodies that do not sit on the world grid: tripwire, pressure
 * plates, cobwebs, berry bushes, portals, anything with an entityInside.
 *
 * The world projection keeps one block per world cell and the first block to reach a cell keeps it. A
 * string between two hooks on a body half a block off the grid owned no cell at all, so nothing ever
 * stepped into it. Here the entity's box is tested against the body's own cells, every block included.
 */
public final class KontraContacts {
    private KontraContacts() {}

    public static void apply(ServerLevel level, Entity entity, InsideBlockEffectApplier.StepBasedCollector effects) {
        var bodies = KoperPhys.all();
        if (bodies.isEmpty()) return;
        String levelKey = KoperPhys.levelKey(level);
        AABB box = entity.getBoundingBox().deflate(1.0E-5);
        Vec3 centre = box.getCenter();
        double reach = Math.sqrt(box.getXsize() * box.getXsize() + box.getYsize() * box.getYsize()
            + box.getZsize() * box.getZsize()) * .5;
        KhysBodyBuckets.forEachNear(level, centre.x, centre.y, centre.z, reach, (id, data) -> {
            // a body on the grid is one block per cell, the projection is exact there and handles it
            if (data.aligned || data.blocks.isEmpty() || !data.levelKey().equals(levelKey)) return true;
            float[] pos = KoperPhys.getCachedPos(id);
            if (pos == null) return true;
            double far = data.cachedRadius + reach;
            if (centre.distanceToSqr(pos[0], pos[1], pos[2]) > far * far) return true;
            touch(level, entity, effects, id, data, box);
            return entity.isAlive();
        });
    }

    private static void touch(ServerLevel level, Entity entity, InsideBlockEffectApplier.StepBasedCollector effects,
                              long id, KontraEntry data, AABB box) {
        KontraGrid grid = data.grid(id);
        BlockPos anchor = grid.anchor();
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (int corner = 0; corner < 8; corner++) {
            Vec3 at = KontraRay.worldPointToGrid(id, data, new Vec3((corner & 1) == 0 ? box.minX : box.maxX,
                (corner & 2) == 0 ? box.minY : box.maxY, (corner & 4) == 0 ? box.minZ : box.maxZ));
            if (at == null) return;
            minX = Math.min(minX, at.x); maxX = Math.max(maxX, at.x);
            minY = Math.min(minY, at.y); maxY = Math.max(maxY, at.y);
            minZ = Math.min(minZ, at.z); maxZ = Math.max(maxZ, at.z);
        }
        int x0 = (int)Math.floor(minX) - anchor.getX(), x1 = (int)Math.floor(maxX) - anchor.getX();
        int y0 = (int)Math.floor(minY) - anchor.getY(), y1 = (int)Math.floor(maxY) - anchor.getY();
        int z0 = (int)Math.floor(minZ) - anchor.getZ(), z1 = (int)Math.floor(maxZ) - anchor.getZ();
        BlockPos.MutableBlockPos local = new BlockPos.MutableBlockPos();
        for (int x = x0; x <= x1; x++) for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) {
            BlockState state = data.blocks.get(local.set(x, y, z));
            if (state == null || state.isAir()) continue;
            BlockPos gridPos = grid.toGrid(local);
            KontraGridContext.run(grid, () -> {
                VoxelShape shape = state.getEntityInsideCollisionShape(level, gridPos, entity);
                if (shape.isEmpty() || !inside(level, grid, shape, gridPos, box)) return;
                effects.advanceStep(0);
                state.entityInside(level, gridPos, entity, effects, true);
            });
            if (!entity.isAlive()) return;
        }
    }

    private static boolean inside(ServerLevel level, KontraGrid grid, VoxelShape shape, BlockPos gridPos, AABB entityBox) {
        for (AABB part : shape.toAabbs()) {
            KontraEntityQuery query = KontraEntityQuery.of(level, grid, part.move(gridPos));
            if (query != null && query.intersects(entityBox)) return true;
        }
        return false;
    }
}
