package com.koper.koper_lib.mixin;

import com.koper.koper_lib.coremod.KoperCore;
import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.scope.KhysScope;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.kinetics.base.BlockBreakingKineticBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Consumer;

@Mixin(value = BlockBreakingKineticBlockEntity.class, remap = false)
public abstract class KontraCreateContraptionBlockBreakerMixin {
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private net.minecraft.world.level.block.state.BlockState koperlib$readPhysicalTarget(
            Level level, BlockPos target, Operation<net.minecraft.world.level.block.state.BlockState> original) {
        var breaker = (BlockBreakingKineticBlockEntity) (Object) this;
        if (level instanceof ServerLevel server && KontraGrid.inGridRegion(breaker.getBlockPos())) {
            var grid = KoperPhys.gridAtLogicalExact(server, breaker.getBlockPos());
            if (grid == null) {
                var failure = new IllegalStateException("Create block breaker has no owning body at " + breaker.getBlockPos());
                KoperCore.LOGGER.error("[KhysicsCreate] Cannot read a block breaker target", failure);
                throw failure;
            }
            return grid.getBlockState(server, target);
        }
        return original.call(level, target);
    }

    @WrapOperation(method = "onBlockBroken", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/foundation/utility/BlockHelper;destroyBlock(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;FLjava/util/function/Consumer;)V"))
    private void koperlib$breakExternalWorldCell(Level level, BlockPos target, float effectChance,
                                                Consumer<ItemStack> drops, Operation<Void> original) {
        if (!(level instanceof ServerLevel server) || !KontraGrid.inGridRegion(target)) {
            original.call(level, target, effectChance, drops);
            return;
        }
        var breaker = (BlockBreakingKineticBlockEntity) (Object) this;
        var grid = KoperPhys.gridAtLogicalExact(server, breaker.getBlockPos());
        if (grid == null) {
            var failure = new IllegalStateException("Create block breaker has no owning body at " + breaker.getBlockPos());
            KoperCore.LOGGER.error("[KhysicsCreate] Cannot resolve a block breaker target", failure);
            throw failure;
        }
        if (grid.ownsGridPos(target)) {
            original.call(level, target, effectChance, drops);
            return;
        }
        BlockPos worldTarget = grid.physicalCellOf(server, target);
        if (worldTarget == null) {
            var failure = new IllegalStateException("Create block breaker has no target pose for body " + grid.kontraId());
            KoperCore.LOGGER.error("[KhysicsCreate] Cannot transform a block breaker target", failure);
            throw failure;
        }
        // The loot callback captures the logical target; its entity spawn still needs the body frame.
        Consumer<ItemStack> gridDrops = stack -> KontraGridContext.run(grid, () -> drops.accept(stack));
        try {
            KhysScope.REAL_WORLD_LOOKUP.run(() -> KontraGridContext.outside(() -> {
                if (!server.getBlockState(worldTarget).isAir())
                    original.call(level, worldTarget, effectChance, gridDrops);
                return null;
            }));
        } finally {
            grid.invalidateExternalCache();
        }
    }
}
