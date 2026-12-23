package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateBogeyFrame;
import com.mojang.blaze3d.vertex.PoseStack;
import com.zurrtum.create.client.content.trains.entity.CarriageContraptionEntityRenderer.CarriageBogeyRenderState;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = CarriageBogeyRenderState.class, remap = false)
public abstract class KontraCreateContraptionBogeyStateMixin implements KoperCreateBogeyFrame {
    @Unique private Vec3 koperlib$offset;

    @Override public void koperlib$mountOffset(Vec3 offset) { koperlib$offset = offset; }

    @Inject(method = "submit", at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/vertex/PoseStack;pushPose()V", shift = At.Shift.AFTER))
    private void koperlib$positionBogey(PoseStack pose, SubmitNodeCollector collector, CallbackInfo ci) {
        if (koperlib$offset != null) pose.translate(koperlib$offset.x, koperlib$offset.y, koperlib$offset.z);
    }
}
