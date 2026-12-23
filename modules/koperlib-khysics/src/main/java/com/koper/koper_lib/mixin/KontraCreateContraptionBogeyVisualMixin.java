package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateBogeyFrame;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import com.zurrtum.create.client.content.contraptions.render.OrientedContraptionVisual;
import com.zurrtum.create.client.content.trains.entity.CarriageContraptionVisual;
import com.zurrtum.create.client.flywheel.api.visualization.VisualizationContext;
import com.zurrtum.create.content.trains.entity.CarriageBogey;
import com.zurrtum.create.content.trains.entity.CarriageContraptionEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = CarriageContraptionVisual.class, remap = false)
public abstract class KontraCreateContraptionBogeyVisualMixin extends OrientedContraptionVisual<CarriageContraptionEntity> {
    private KontraCreateContraptionBogeyVisualMixin(VisualizationContext context, CarriageContraptionEntity entity, float partialTick) {
        super(context, entity, partialTick);
    }

    @WrapOperation(method = "animate", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/client/content/trains/entity/CarriageContraptionEntityRenderer;translateBogey(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/zurrtum/create/content/trains/entity/CarriageBogey;IFFFF)V"))
    private void koperlib$followWagon(PoseStack pose, CarriageBogey bogey, int spacing, float yaw,
            float pitch, float bogeyYaw, float bogeyPitch, Operation<Void> original, float partialTick) {
        var offset = KoperCreateBogeyFrame.mountOffset(entity, partialTick, bogey.isLeading ? 0 : spacing);
        if (offset != null) {
            pose.translate(offset.x, offset.y, offset.z);
            spacing = 0;
        }
        original.call(pose, bogey, spacing, yaw, pitch, bogeyYaw, bogeyPitch);
    }
}
