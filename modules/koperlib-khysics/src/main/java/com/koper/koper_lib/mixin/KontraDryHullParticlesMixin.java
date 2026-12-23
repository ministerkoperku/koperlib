package com.koper.koper_lib.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.WaterFluid;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// world water inside a hull's dry air makes no sound and no underwater specks (KhysDryHull)
@Mixin(WaterFluid.class)
public abstract class KontraDryHullParticlesMixin {
    @Inject(method = "animateTick", at = @At("HEAD"), cancellable = true)
    private void koper$dryHullQuiet(Level level, BlockPos pos, FluidState state, RandomSource random, CallbackInfo ci) {
        if (level.isClientSide() && com.koper.koper_lib.physics.KhysDryHull.CLIENT_DRY.dry(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5))
            ci.cancel();
    }
}
