package com.koper.koper_lib.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.contraptions.gantry.GantryCarriageBlockEntity;
import com.zurrtum.create.content.contraptions.gantry.GantryContraptionEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(GantryCarriageBlockEntity.class)
public abstract class KontraCreateContraptionGantryAssemblyMixin {
    @WrapOperation(method = "tryAssemble", at = @At(value = "INVOKE",
            target = "Lcom/zurrtum/create/content/contraptions/gantry/GantryContraptionEntity;setPosRaw(DDD)V"))
    private void koperlib$bindSpawnFrame(GantryContraptionEntity child, double x, double y, double z,
            Operation<Void> original) {
        child.setPos(x, y, z);
    }
}
