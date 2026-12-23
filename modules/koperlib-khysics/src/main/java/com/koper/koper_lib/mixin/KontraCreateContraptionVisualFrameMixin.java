package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import com.zurrtum.create.client.content.contraptions.render.ContraptionVisual;
import com.zurrtum.create.client.flywheel.api.visualization.VisualizationContext;
import com.zurrtum.create.client.flywheel.lib.visual.AbstractEntityVisual;
import com.zurrtum.create.content.contraptions.AbstractContraptionEntity;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// the Flywheel/Kender half of KontraCreateContraptionRendererMixin. Create builds the embedding from
// the child's tick-lerped world position and its own rotation only, so on a body the child neither
// turned with the body nor sat where the body was drawn (bearing "not moving with the kontraption")
@Mixin(ContraptionVisual.class)
public abstract class KontraCreateContraptionVisualFrameMixin extends AbstractEntityVisual<AbstractContraptionEntity> {
    private KontraCreateContraptionVisualFrameMixin(VisualizationContext ctx, AbstractContraptionEntity entity, float partialTick) {
        super(ctx, entity, partialTick);
    }

    @WrapOperation(method = "setEmbeddingMatrices", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/client/content/contraptions/render/ContraptionVisual;transform(Lcom/mojang/blaze3d/vertex/PoseStack;F)V"))
    private void koperlib$embedInParentFrame(ContraptionVisual<?> self, PoseStack matrix, float partialTick, Operation<Void> original) {
        long now = System.nanoTime();
        float[] q = KoperCreateContraptions.parentRotation(entity);
        if (q != null) {
            net.minecraft.world.phys.Vec3 fix = KoperCreateContraptions.renderCorrection(entity, partialTick, now);
            matrix.translate(fix.x, fix.y, fix.z);
            matrix.rotate(new Quaternionf(q[0], q[1], q[2], q[3]));
        }
        original.call(self, matrix, partialTick);
    }
}
