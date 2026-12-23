package com.koper.koper_lib.kfx.mixin;

import com.koper.koper_lib.kfx.deep.KfxDeepRenderer;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class KfxShakeMixin {
    // the tilt of a hurt player: it moves the world and the hand alike, never where the player aims
    @Inject(method = "bobHurt", at = @At("HEAD"))
    private void kfx$shake(CameraRenderState camera, PoseStack pose, CallbackInfo ci) {
        float power = KfxDeepRenderer.shake();
        if (power < 0.01f) return;
        double t = System.nanoTime() / 1.0e9;
        pose.rotateDegrees(Axis.XP, power * (float)(Math.sin(t * 71) * 0.6 + Math.sin(t * 113 + 1) * 0.4));
        pose.rotateDegrees(Axis.YP, power * (float)(Math.sin(t * 83 + 2) * 0.6 + Math.sin(t * 127 + 3) * 0.4));
        pose.rotateDegrees(Axis.ZP, power * (float)(Math.sin(t * 59 + 4) * 0.7));
    }
}
