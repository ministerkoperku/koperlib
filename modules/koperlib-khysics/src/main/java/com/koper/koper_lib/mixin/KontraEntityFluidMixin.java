package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KhysBodyFluids;
import com.koper.koper_lib.physics.scope.KhysScope;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.injection.At;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityFluidInteraction;
import org.spongepowered.asm.mixin.Mixin;

// an entity's own fluid check runs in the ENTITY_FLUID scope: inside it, Level.getFluidState also sees
// water held by bodies (KontraFluidLookupMixin). without it water on a body was only drawn: nothing in it
// was wet, nobody swam, fire stayed lit (owner, KL-90, KL-118)
@Mixin(EntityFluidInteraction.class)
public abstract class KontraEntityFluidMixin {
    // vanilla skips the whole check when no world section around holds fluid; a pool on a body puts none
    // there. only when a body with water is near does the check go on, the rest keeps the fast skip
    @org.spongepowered.asm.mixin.injection.Inject(method = "hasFluidAndLoaded", at = @org.spongepowered.asm.mixin.injection.At("RETURN"), cancellable = true)
    private static void koper$bodyWaterNear(net.minecraft.world.level.Level level, int x0, int y0, int z0, int x1, int y1, int z1,
                                            org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValue() || !level.hasChunksAt(x0, z0, x1, z1)) return;
        boolean near = level instanceof net.minecraft.server.level.ServerLevel server
            ? com.koper.koper_lib.physics.KhysBodyFluids.nearServer(server, x0, y0, z0, x1 + 1, y1 + 1, z1 + 1)
            : com.koper.koper_lib.physics.KhysBodyFluids.CLIENT.near(x0, y0, z0, x1 + 1, y1 + 1, z1 + 1);
        if (near) cir.setReturnValue(true);
    }

    @WrapOperation(method = "update", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/BlockGetter;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"))
    private FluidState koper$bodyWaterSample(BlockGetter level, BlockPos pos, Operation<FluidState> original,
                                             Entity entity, boolean ignoreCurrent) {
        var box = entity.getFluidInteractionBox();
        if (box == null) return original.call(level, pos);
        double x = Math.clamp(entity.getX(), pos.getX() + 1e-5, pos.getX() + 1 - 1e-5);
        double z = Math.clamp(entity.getZ(), pos.getZ() + 1e-5, pos.getZ() + 1 - 1e-5);
        double minY = Math.max(box.minY, pos.getY());
        double maxY = Math.min(box.maxY, pos.getY() + 1);
        double y = pos.getX() == entity.getBlockX() && pos.getZ() == entity.getBlockZ()
                && entity.getEyeY() >= minY && entity.getEyeY() < maxY ? entity.getEyeY() : (minY + maxY) * .5;
        return KhysBodyFluids.sampleAt(new Vec3(x, y, z), false, () -> original.call(level, pos));
    }

    @WrapMethod(method = "update")
    private boolean koper$bodyWater(Entity entity, boolean ignoreCurrent, Operation<Boolean> original) {
        try (var ignored = KhysScope.ENTITY_FLUID.enter()) {
            return original.call(entity, ignoreCurrent);
        }
    }
}
