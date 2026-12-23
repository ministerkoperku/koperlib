package com.koper.koper_lib.mixin;

import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// MC writes this frame's fog (End fog, blindness, water, render-distance fade) into its Fog UBO here,
// right before LevelRenderer.render. Kender draws mobs and bodies with its own shaders, so it copies
// the same numbers; KenderGeoDrawMixin hands them to the shader together with the camera.
@Mixin(FogRenderer.class)
public class KenderFogMixin {
    @Inject(method = "updateBuffer(Lnet/minecraft/client/renderer/fog/FogData;)V", at = @At("HEAD"))
    private void koperlib$captureFog(FogData fog, CallbackInfo ci) {
        com.koper.koper_lib.kender.KenderFrame.captureFog(fog.color.x, fog.color.y, fog.color.z, fog.color.w,
            fog.environmentalStart, fog.environmentalEnd, fog.renderDistanceStart, fog.renderDistanceEnd);
    }
}
