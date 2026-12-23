package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraRagdollVisualState;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// places the whole drawn entity on its ragdoll trunk, around whatever renderer draws it.
// WrapOperation, not Redirect: kodel's bedrock actor draw wraps the same call and a redirect would eat it
@Mixin(EntityRenderDispatcher.class)
public abstract class KontraRagdollDispatchMixin {
    @WrapOperation(method = "submit", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/entity/EntityRenderer;submit(Lnet/minecraft/client/renderer/entity/state/EntityRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
    private void koperlib$ragdollPose(EntityRenderer<?, ?> renderer, EntityRenderState state, PoseStack pose,
                                      SubmitNodeCollector collector, CameraRenderState camera, Operation<Void> original) {
        var visual = (KontraRagdollVisualState) state;
        Vec3 t = visual.koperlib$ragdollTranslation();
        if (t == null) { original.call(renderer, state, pose, collector, camera); return; }
        pose.pushPose();
        pose.translate((float) t.x, (float) t.y, (float) t.z);
        pose.rotate(visual.koperlib$ragdollRotation());
        try {
            original.call(renderer, state, pose, collector, camera);
        } finally {
            pose.popPose();
        }
    }
}
