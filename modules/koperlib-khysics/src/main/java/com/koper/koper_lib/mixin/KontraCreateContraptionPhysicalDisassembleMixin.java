package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperPhysicalTrains;
import com.zurrtum.create.content.trains.entity.Train;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = Train.class, remap = false)
public abstract class KontraCreateContraptionPhysicalDisassembleMixin {
    @Inject(method = "disassemble", at = @At("HEAD"), cancellable = true)
    private void koperlib$bodiesFirst(CallbackInfoReturnable<Boolean> cir) {
        Train self = (Train) (Object) this;
        if (self.canDisassemble() && !KoperPhysicalTrains.beforeDisassemble(self)) cir.setReturnValue(false);
    }
}
