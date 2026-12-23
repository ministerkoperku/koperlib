package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraPlayerVisualState;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.entity.Pose;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LivingEntityRenderer.class)
public class KontraBedRenderMixin {
    @Inject(method = "submit(Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
        at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;pushPose()V", shift = At.Shift.AFTER))
    private void koperlib$rotateSleeper(LivingEntityRenderState state, PoseStack stack,
            SubmitNodeCollector collector, CameraRenderState camera, CallbackInfo ci) {
        if (!state.hasPose(Pose.SLEEPING) || !(state instanceof KontraPlayerVisualState visual)) return;
        float[] q = visual.koperlib$getKontraRot();
        if (q == null) return;
        // Rotate before vanilla shifts the model toward the foot of the bed.
        stack.rotate(new Quaternionf(q[0], q[1], q[2], q[3]));
    }
}
