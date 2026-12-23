package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperPhysicalTrains;
import com.zurrtum.create.content.trains.station.StationBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = StationBlockEntity.class, remap = false)
public abstract class KontraCreateContraptionPhysicalTrainMixin {
    @Inject(method = "assemble", at = @At("RETURN"))
    private void koperlib$liftOntoBodies(java.util.UUID player, CallbackInfo ci) {
        KoperPhysicalTrains.afterAssemble((StationBlockEntity) (Object) this);
    }
}
