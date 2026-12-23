package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KhysBodyFluids;
import com.koper.koper_lib.physics.scope.KhysScope;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.injection.At;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;

// sprint swimming asks the level for the fluid at the feet directly: same scope as the fluid check
@Mixin(Entity.class)
public abstract class KontraEntitySwimMixin {
    // the blocks an entity is inside (a bubble column pushing it, a cobweb slowing it) are applied by the
    // client for the local player as well; it saw body blocks only where the crosshair was, so a bubble
    // column on a body pushed only on the server and the client fought it (owner: works now and then)
    @WrapMethod(method = "applyEffectsFromBlocks(Ljava/util/List;)V")
    private void koper$bodyBlocksInside(java.util.List<?> movements, Operation<Void> original) {
        try (var ignored = KhysScope.ENTITY_INSIDE.enter(); var fluids = KhysScope.ENTITY_FLUID.enter()) {
            original.call(movements);
        }
    }

    @WrapOperation(method = "updateSwimming", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"))
    private FluidState koper$bodyWaterSwim(Level level, BlockPos pos, Operation<FluidState> original) {
        var self = (Entity) (Object) this;
        try (var ignored = KhysScope.ENTITY_FLUID.enter()) {
            return KhysBodyFluids.sampleAt(self.position().add(0, .02, 0), true, () -> original.call(level, pos));
        }
    }
}
