package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraLightSpill;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(EntityRenderer.class)
public abstract class KontraEntityLightMixin {
    @Inject(method = "getPackedLightCoords", at = @At("RETURN"), cancellable = true)
    private void koper$bodyLight(Entity entity, float partialTick, CallbackInfoReturnable<Integer> cir) {
        int packed = cir.getReturnValueI();
        int host = LightCoordsUtil.block(packed);
        if (host < 15) {
            int body = KontraLightSpill.entityLight(entity.getLightProbePosition(partialTick));
            if (body > host) cir.setReturnValue(LightCoordsUtil.withBlock(packed, body));
        }
    }
}
