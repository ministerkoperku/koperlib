package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.zurrtum.create.client.content.contraptions.pulley.PulleyRenderer;
import com.zurrtum.create.content.contraptions.pulley.PulleyBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// owner report 2026-10-24: rope segments on a body drew as other blocks. Create sizes the rope from
// the child's world Y minus the pulley's grid Y, two frames apart, so the rope came out absurdly long.
// on a body the BE's own interpolated offset is already in one frame; Create only used the entity for smoothness
@Mixin(PulleyRenderer.class)
public abstract class KontraCreateContraptionRopeFrameMixin {
    @Inject(method = "getBlockEntityOffset", at = @At("HEAD"), cancellable = true)
    private static void koperlib$ropeInGridFrame(float partialTick, PulleyBlockEntity be, CallbackInfoReturnable<Float> cir) {
        var child = be.getAttachedContraption();
        if (child != null && KoperCreateContraptions.inParentFrame(child))
            cir.setReturnValue(be.getInterpolatedOffset(partialTick));
    }
}
