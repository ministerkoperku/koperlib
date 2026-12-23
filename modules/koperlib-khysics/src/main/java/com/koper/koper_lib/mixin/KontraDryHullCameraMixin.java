package com.koper.koper_lib.mixin;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Camera;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// Camera fog covers the entire frame. A submerged dry cabin still has air around its camera.
@Environment(EnvType.CLIENT)
@Mixin(Camera.class)
public abstract class KontraDryHullCameraMixin {
    @Shadow private Vec3 position;

    @Inject(method = "getFluidInCamera", at = @At("RETURN"), cancellable = true)
    private void koper$dryHullFog(CallbackInfoReturnable<FogType> cir) {
        if (cir.getReturnValue() != FogType.WATER || position == null) return;
        if (com.koper.koper_lib.kender.KhysDryHullClient.cameraState(position.x, position.y, position.z) != 0)
            cir.setReturnValue(FogType.NONE);
    }
}
