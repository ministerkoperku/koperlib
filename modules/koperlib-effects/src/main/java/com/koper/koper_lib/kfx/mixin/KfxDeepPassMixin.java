package com.koper.koper_lib.kfx.mixin;

import com.koper.koper_lib.kfx.KfxRenderer;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class KfxDeepPassMixin {
    // by the time the volumes draw, the game has set the hand's projection: another field of view and no
    // view bobbing. the world's is kept from here
    @Inject(method = "renderLevel", at = @At(value = "INVOKE", shift = At.Shift.AFTER, ordinal = 0,
        target = "Lcom/mojang/blaze3d/systems/RenderSystem;setProjectionMatrix(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lcom/mojang/blaze3d/ProjectionType;)V"))
    private void kfx$worldProjection(CallbackInfo ci) {
        KfxRenderer.worldProjection = RenderSystem.getProjectionMatrixBuffer();
    }

    // the last moment the world's depth still exists. Iris is done when the level render returns and
    // GreenMarine at the head of this method, so the volumes land on the shader pack's finished picture
    @Inject(method = "render3dHud", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;clearDepthTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V"))
    private void kfx$volumes(CallbackInfo ci) {
        KfxRenderer.drawVolumes((GameRenderer)(Object)this);
    }
}
