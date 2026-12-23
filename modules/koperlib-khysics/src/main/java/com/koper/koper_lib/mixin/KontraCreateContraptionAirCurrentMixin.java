package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateWind;
import com.zurrtum.create.content.kinetics.fan.AirCurrent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// a fan's air current also pushes the physics bodies it reaches, not only entities
@Mixin(value = AirCurrent.class, remap = false)
public abstract class KontraCreateContraptionAirCurrentMixin {
    @Inject(method = "tick", at = @At("TAIL"))
    private void koperlib$blowBodies(CallbackInfo ci) {
        KoperCreateWind.fromWorldCurrent((AirCurrent) (Object) this);
    }
}
