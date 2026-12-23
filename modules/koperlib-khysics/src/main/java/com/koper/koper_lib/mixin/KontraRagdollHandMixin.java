package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraRagdollClient;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// a tumbling head camera with a steady hand in front of it looks wrong; the hand goes while limp
@Mixin(GameRenderer.class)
public abstract class KontraRagdollHandMixin {
    @Inject(method = "renderItemInHand", at = @At("HEAD"), cancellable = true)
    private void koperlib$noHandWhileLimp(CallbackInfo ci) {
        if (KontraRagdollClient.localRagdolled()) ci.cancel();
    }
}
