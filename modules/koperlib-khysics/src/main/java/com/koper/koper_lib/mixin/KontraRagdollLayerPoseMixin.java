package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraRagdollClient;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// layers that hang things on limbs (held items, worn heads) read the parent model right after this
// setupAnim, long before the model itself is drawn; they must see the bones too. an inject after
// the call, since another mod already redirects it
@Mixin(LivingEntityRenderer.class)
public abstract class KontraRagdollLayerPoseMixin {
    @Inject(method = "submit(Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/model/EntityModel;setupAnim(Ljava/lang/Object;)V", shift = At.Shift.AFTER))
    private void koperlib$layerBones(LivingEntityRenderState state, PoseStack pose, SubmitNodeCollector collector,
                                     CameraRenderState camera, CallbackInfo ci) {
        KontraRagdollClient.applyBones(((LivingEntityRenderer<?, ?, ?>) (Object) this).getModel(), state);
    }
}
