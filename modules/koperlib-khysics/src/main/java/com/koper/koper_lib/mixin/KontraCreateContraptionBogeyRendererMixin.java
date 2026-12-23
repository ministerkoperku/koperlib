package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateBogeyFrame;
import com.zurrtum.create.client.content.trains.entity.CarriageContraptionEntityRenderer;
import com.zurrtum.create.client.content.trains.entity.CarriageContraptionEntityRenderer.CarriageBogeyRenderState;
import com.zurrtum.create.client.content.trains.entity.CarriageContraptionEntityRenderer.CarriageContraptionState;
import com.zurrtum.create.content.trains.entity.CarriageContraptionEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = CarriageContraptionEntityRenderer.class, remap = false)
public abstract class KontraCreateContraptionBogeyRendererMixin {
    @Inject(method = "extractRenderState(Lcom/zurrtum/create/content/trains/entity/CarriageContraptionEntity;Lcom/zurrtum/create/client/content/trains/entity/CarriageContraptionEntityRenderer$CarriageContraptionState;F)V",
        at = @At("RETURN"))
    private void koperlib$followWagon(CarriageContraptionEntity entity, CarriageContraptionState state,
            float partialTick, CallbackInfo ci) {
        koperlib$mount(state.firstBogey, entity, partialTick);
        koperlib$mount(state.secondBogey, entity, partialTick);
    }

    @Unique
    private static void koperlib$mount(CarriageBogeyRenderState bogey, CarriageContraptionEntity entity, float partialTick) {
        if (bogey == null) return;
        var offset = KoperCreateBogeyFrame.mountOffset(entity, partialTick, -bogey.offsetZ);
        if (offset == null) return;
        ((KoperCreateBogeyFrame) bogey).koperlib$mountOffset(offset);
        bogey.offsetZ = 0;
    }
}
