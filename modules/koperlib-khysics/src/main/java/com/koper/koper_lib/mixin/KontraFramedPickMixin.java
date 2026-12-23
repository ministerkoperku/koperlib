package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraRideClient;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// once per frame, right before the crosshair pick and the render extract: carried entities go to their
// spot on the body as it is drawn at this partial tick, so what is hit is what is seen
@Environment(EnvType.CLIENT)
@Mixin(Minecraft.class)
public abstract class KontraFramedPickMixin {
    @Inject(method = "pick(F)V", at = @At("HEAD"))
    private void koper$placeFramed(float partialTicks, CallbackInfo ci) {
        KontraRideClient.placeFramed(partialTicks);
    }
}
