package com.koper.koper_lib.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import net.minecraft.client.renderer.LevelRenderer;
import org.lwjgl.vulkan.VK12;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// kender's world geometry (bodies' solid blocks among it) went in when the main pass closed, after MC's
// translucent features: water on a body had already written depth over the floor and walls behind it, so
// looking into a pool on a body showed the sky through them (owner, KL-117). draw it where MC switches
// to translucent instead; the close-of-pass draw then finds the frame consumed and skips
@Mixin(LevelRenderer.class)
public abstract class KenderBeforeTranslucentMixin {
    @Inject(method = "executeClassicTransparency", at = @At("HEAD"), require = 0)
    private void koperlib$solidsBeforeTranslucent(
            net.minecraft.client.renderer.chunk.ChunkSectionsToRender sections,
            net.minecraft.client.renderer.feature.FeatureRenderDispatcher.PreparedFrame featureFrame,
            RenderPass renderPass, CallbackInfo ci) {
        if (com.koper.koper_lib.kender.KenderConfig.get().renderMode()
                != com.koper.koper_lib.kender.KenderConfig.RenderMode.KOPERLIB) return;
        if (!com.koper.koper_lib.kender.KenderFrame.frameArmed()) return;
        if (!(renderPass instanceof FrontendRenderPassAccessor front)) return;
        if (!(front.koperlib$backend() instanceof VulkanRenderPass vk)) return;
        var acc = (VulkanRenderPassAccessor) (Object) vk;
        if (acc.koperlib$cmd() == null || !acc.koperlib$hasDepth()) return;
        try {
            // owner 2026-12-09, pressure glass on a plane: kender's opaque entities and block entities went in
            // when the pass closed, after every translucent layer. on a body the glass writes no depth and the
            // seat inside was painted over it; in the world translucent terrain does write depth and the mob
            // inside vanished. they are opaque, so they go here with the solids, before anything translucent
            com.koper.koper_lib.kender.KenderFrame.drawEntitiesInPass(acc.koperlib$cmd().address(),
                acc.koperlib$width(), acc.koperlib$height(), com.koper.koper_lib.kender.KenderEntityBatch.OPAQUE_PASS);
            com.koper.koper_lib.kender.KenderFrame.drawVulkanInPass(acc.koperlib$cmd().address(),
                acc.koperlib$width(), acc.koperlib$height(), acc.koperlib$label());
        } finally {
            // MC keeps drawing in this pass: put its pipeline back and make its next draw rebind descriptors
            var pipeline = acc.koperlib$pipeline();
            if (pipeline != null)
                VK12.vkCmdBindPipeline(acc.koperlib$cmd(), 0, pipeline.withDepthPipeline());
            acc.koperlib$setAnyDescriptorDirty(true);
        }
    }
}
