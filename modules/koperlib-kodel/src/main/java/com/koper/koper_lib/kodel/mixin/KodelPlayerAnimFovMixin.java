package com.koper.koper_lib.kodel.mixin;

import com.koper.koper_lib.kodel.KodelPlayerAnim;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// a first person clip's camera bone zooms: its scale multiplies the field of view
@Mixin(Camera.class)
public abstract class KodelPlayerAnimFovMixin {

    @Inject(method = "calculateFov", at = @At("RETURN"), cancellable = true)
    private void koperlib$clipZoom(float partialTicks, CallbackInfoReturnable<Float> cir) {
        float mul = KodelPlayerAnim.fovMultiplier();
        if (mul != 1f && Minecraft.getInstance().options.getCameraType().isFirstPerson())
            cir.setReturnValue(cir.getReturnValue() * mul);
    }
}
