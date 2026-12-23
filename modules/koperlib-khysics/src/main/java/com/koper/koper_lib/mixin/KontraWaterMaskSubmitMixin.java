package com.koper.koper_lib.mixin;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.feature.CustomFeatureRenderer;
import net.minecraft.client.renderer.feature.phase.SimpleFeatureRenderPhase;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import com.mojang.blaze3d.vertex.PoseStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// vanilla sends only models to the water mask phase (the boat's patch). custom geometry in the water
// mask type goes there too, so a hull can mask world water with its own air cells (KhysDryHullClient)
@Environment(EnvType.CLIENT)
@Mixin(SubmitNodeCollection.class)
public abstract class KontraWaterMaskSubmitMixin {
    @Shadow @Final public SimpleFeatureRenderPhase waterMask;

    @Inject(method = "submitCustomGeometry", at = @At("HEAD"), cancellable = true)
    private void koper$waterMaskGeometry(PoseStack poseStack, RenderType renderType,
                                         SubmitNodeCollector.CustomGeometryRenderer geometry, CallbackInfo ci) {
        if (renderType != RenderTypes.waterMask()) return;
        waterMask.submit(new CustomFeatureRenderer.Submit(poseStack.last().copy(), renderType, geometry));
        ci.cancel();
    }
}
