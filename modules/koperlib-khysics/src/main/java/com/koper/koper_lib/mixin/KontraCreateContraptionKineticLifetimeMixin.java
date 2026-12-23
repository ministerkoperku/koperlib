package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateKinetics;
import com.zurrtum.create.foundation.blockEntity.SmartBlockEntity;
import com.zurrtum.create.content.kinetics.base.KineticBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = SmartBlockEntity.class, remap = false)
public abstract class KontraCreateContraptionKineticLifetimeMixin {
    @Inject(method = "setRemoved", at = @At("HEAD"))
    private void koperlib$retireExternalDrive(CallbackInfo ci) {
        if ((Object) this instanceof KineticBlockEntity kinetic) KoperCreateKinetics.retire(kinetic);
    }
}
