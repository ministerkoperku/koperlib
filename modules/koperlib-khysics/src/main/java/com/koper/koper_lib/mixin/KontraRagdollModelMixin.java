package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraRagdollClient;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// each drawn model, armour and other layers sharing the part tree included, gets its bones
@Mixin(ModelFeatureRenderer.class)
public abstract class KontraRagdollModelMixin {
    @Inject(method = "prepareModel", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/model/Model;renderToBuffer(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;III)V"))
    private void koperlib$bones(ModelFeatureRenderer.Submit<?> submit, CallbackInfo ci) {
        KontraRagdollClient.applyBones(submit.model(), submit.state());
    }
}
