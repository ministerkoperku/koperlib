package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraTerrainLight;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.BlockLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(BlockLightEngine.class)
abstract class KontraTerrainEmissionMixin {
    @ModifyExpressionValue(method = "getEmission", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/block/state/BlockState;getLightEmission()I"))
    private int koperlib$terrainEmission(int vanilla, long position, BlockState state) {
        int extra = KontraTerrainLight.emission(this, position);
        return extra > vanilla && state.getLightDampening() < 15 ? extra : vanilla;
    }
}
