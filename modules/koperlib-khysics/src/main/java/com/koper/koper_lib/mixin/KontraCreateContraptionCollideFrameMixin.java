package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.query.KhysGridCollisionView;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.contraptions.AbstractContraptionEntity;
import com.zurrtum.create.content.contraptions.ContraptionCollider;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ContraptionCollider.class)
public abstract class KontraCreateContraptionCollideFrameMixin {
    @WrapOperation(method = "isCollidingWithWorld", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private static BlockState koperlib$readPhysicalCollisionView(Level level, BlockPos pos, Operation<BlockState> original) {
        KontraGrid grid = KontraGridContext.active();
        if (level instanceof ServerLevel server && grid != null && KontraGrid.inGridRegion(pos))
            return new KhysGridCollisionView(server, grid).stateAt(pos);
        return original.call(level, pos);
    }

    // a pulley on a body lowered its load straight through the deck: Create tests the next cell against
    // the world at the child's world position, where the deck is not. the deck lives at grid addresses,
    // so a bound child is tested from its grid anchor. only the terrain test; entity-vs-entity stays in world
    @WrapOperation(method = "collideBlocks", at = @At(value = "INVOKE", ordinal = 0,
        target = "Lcom/zurrtum/create/content/contraptions/AbstractContraptionEntity;position()Lnet/minecraft/world/phys/Vec3;"))
    private static Vec3 koperlib$terrainInGridFrame(AbstractContraptionEntity entity, Operation<Vec3> original) {
        return KoperCreateContraptions.framePosition(entity, original.call(entity));
    }

    // Create treats an unloaded cell as a wall. grid addresses never have chunks, so a piston on a body
    // stopped dead the moment its head left the body's own cells. the grid answers those cells itself
    @WrapOperation(method = "isCollidingWithWorld", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;isLoaded(Lnet/minecraft/core/BlockPos;)Z"))
    private static boolean koperlib$gridCellsAreLoaded(Level level, BlockPos pos, Operation<Boolean> original) {
        return KontraGrid.inGridRegion(pos) || original.call(level, pos);
    }

    @org.spongepowered.asm.mixin.Unique
    private static boolean koperlib$railRider(com.zurrtum.create.content.contraptions.AbstractContraptionEntity entity) {
        return entity instanceof com.koper.koper_lib.compat.create.KoperCreateContraptionAccess access && !Float.isNaN(access.koperlib$railRiderYaw());
    }

    // the body carries whoever stands on this gear already, Create's own carry would be a second one. the
    // relative motion came out as the train's speed backwards and swept the player off, against the travel
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "collideEntities", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/contraptions/AbstractContraptionEntity;getPrevPositionVec()Lnet/minecraft/world/phys/Vec3;"))
    private static net.minecraft.world.phys.Vec3 koperlib$stillForCollision(com.zurrtum.create.content.contraptions.AbstractContraptionEntity entity, com.llamalad7.mixinextras.injector.wrapoperation.Operation<net.minecraft.world.phys.Vec3> original) {
        return koperlib$railRider(entity) ? entity.position() : original.call(entity);
    }

    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "collideEntities", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/contraptions/AbstractContraptionEntity;getContactPointMotion(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/Vec3;"))
    private static net.minecraft.world.phys.Vec3 koperlib$noSecondCarry(com.zurrtum.create.content.contraptions.AbstractContraptionEntity entity, net.minecraft.world.phys.Vec3 point, com.llamalad7.mixinextras.injector.wrapoperation.Operation<net.minecraft.world.phys.Vec3> original) {
        return koperlib$railRider(entity) ? net.minecraft.world.phys.Vec3.ZERO : original.call(entity, point);
    }
}
