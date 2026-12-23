package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.contraptions.AbstractContraptionEntity;
import com.zurrtum.create.content.contraptions.pulley.PulleyBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// render bounds of a pulley on a body: entity Y is world, the BE is at its grid address
@Mixin(PulleyBlockEntity.class)
public abstract class KontraCreateContraptionPulleyFrameMixin {
    @WrapOperation(method = "createRenderBoundingBox", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/contraptions/AbstractContraptionEntity;getY()D"))
    private double koperlib$gridY(AbstractContraptionEntity entity, Operation<Double> original) {
        return KoperCreateContraptions.frameY(entity, original.call(entity));
    }
}
