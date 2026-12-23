package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraEntityQuery;
import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@link CollisionGetter#isUnobstructed(Entity, VoxelShape)} compares the grid-space voxel shape
 * against world-space entity boxes, which never intersect because grids sit millions of blocks away.
 * Transform each shape box through {@link KontraEntityQuery} so players and mobs block placement
 * on moving bodies just like in the static world.
 */
@Mixin(CollisionGetter.class)
public interface KontraCollisionGetterMixin {
    @Inject(method = "isUnobstructed(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/shapes/VoxelShape;)Z",
        at = @At("HEAD"), cancellable = true)
    private void koperlib$gridUnobstructed(Entity source, VoxelShape shape, CallbackInfoReturnable<Boolean> cir) {
        if (!((Object) this instanceof ServerLevel level) || shape.isEmpty()) return;
        KontraGrid grid = KontraGridContext.active();
        if (!KontraEntityQuery.isGridQuery(level, grid, shape.bounds())) return;
        for (AABB box : shape.toAabbs()) {
            KontraEntityQuery query = KontraEntityQuery.of(level, grid, box);
            if (query == null) continue;
            boolean blocked = !KontraGridContext.outside(() ->
                level.getEntities(source, query.bounds(), entity ->
                    !entity.isRemoved()
                    && entity.blocksBuilding
                    && (source == null || !entity.isPassengerOfSameVehicle(source))
                    && query.intersects(entity.getBoundingBox()))).isEmpty();
            if (blocked) {
                cir.setReturnValue(false);
                return;
            }
        }
        cir.setReturnValue(true);
    }
}
