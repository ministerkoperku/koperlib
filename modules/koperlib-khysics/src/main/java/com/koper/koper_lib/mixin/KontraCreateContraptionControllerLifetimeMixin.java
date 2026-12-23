package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateRelocation;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.contraptions.bearing.MechanicalBearingBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(MechanicalBearingBlockEntity.class)
public abstract class KontraCreateContraptionControllerLifetimeMixin {
    @WrapOperation(method = "remove", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/contraptions/bearing/MechanicalBearingBlockEntity;disassemble()V"))
    private void koperlib$keepRotatingLoadDuringRelocation(MechanicalBearingBlockEntity controller,
            Operation<Void> original) {
        if (!KoperCreateRelocation.moving(controller.getLevel(), controller.getBlockPos()))
            original.call(controller);
    }
}
