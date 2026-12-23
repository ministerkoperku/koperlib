package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import com.zurrtum.create.client.content.contraptions.render.ContraptionEntityRenderer;
import com.zurrtum.create.content.contraptions.AbstractContraptionEntity;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import com.koper.koper_lib.compat.create.KenderCreateModelScene;
import com.koper.koper_lib.compat.create.KoperCreateModelState;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;

@Mixin(ContraptionEntityRenderer.class)
public abstract class KontraCreateContraptionRendererMixin {
    @Inject(method = "extractRenderState(Lcom/zurrtum/create/content/contraptions/AbstractContraptionEntity;Lcom/zurrtum/create/client/content/contraptions/render/ContraptionEntityRenderer$AbstractContraptionState;F)V", at = @At("HEAD"))
    private void koperlib$resetModelScene(AbstractContraptionEntity entity,
            ContraptionEntityRenderer.AbstractContraptionState state, float partialTick, CallbackInfo ci) {
        ((KoperCreateModelState) state).koperlib$modelScene(KenderCreateModelScene.EMPTY);
    }
    @WrapOperation(method = "extractRenderState", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/client/content/contraptions/render/ContraptionEntityRenderer;createTransform(Lcom/zurrtum/create/content/contraptions/AbstractContraptionEntity;F)Lcom/mojang/blaze3d/vertex/PoseStack$Pose;"))
    private PoseStack.Pose koperlib$renderInsideParentFrame(ContraptionEntityRenderer<?, ?> renderer,
            AbstractContraptionEntity entity, float partialTick, Operation<PoseStack.Pose> original,
            AbstractContraptionEntity extracted, ContraptionEntityRenderer.AbstractContraptionState state, float delta) {
        PoseStack.Pose pose = original.call(renderer, entity, partialTick);
        long now = System.nanoTime();
        float[] q = KoperCreateContraptions.parentRotation(entity);
        if (q != null) {
            Quaternionf parent = new Quaternionf(q[0], q[1], q[2], q[3]);
            pose.pose().rotateLocal(parent);
            pose.normal().rotateLocal(parent);
        // same frame, same pose as the body: vanilla lerps the child on the tick clock, the body
        // is drawn on the snapshot clock, and the gap between them was the visible stutter
            net.minecraft.world.phys.Vec3 fix = KoperCreateContraptions.renderCorrection(entity, partialTick, now);
            pose.pose().translateLocal((float) fix.x, (float) fix.y, (float) fix.z);
        }
        var scene = renderer.getOrCreateClientContraptionLazy(entity.getContraption());
        if (scene != null) ((KoperCreateModelState) state).koperlib$modelScene(
            KenderCreateModelScene.capture(entity, scene, pose, partialTick));
        return pose;
    }

    @Inject(method = "submit(Lcom/zurrtum/create/client/content/contraptions/render/ContraptionEntityRenderer$AbstractContraptionState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V", at = @At("HEAD"))
    private void koperlib$submitModelScene(ContraptionEntityRenderer.AbstractContraptionState state,
            PoseStack pose, SubmitNodeCollector collector, CameraRenderState camera, CallbackInfo ci) {
        KenderCreateModelScene.submit(((KoperCreateModelState) state).koperlib$modelScene(), pose, collector);
    }
}
