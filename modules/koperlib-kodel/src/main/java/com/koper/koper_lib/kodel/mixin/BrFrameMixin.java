package com.koper.koper_lib.kodel.mixin;

import com.koper.koper_lib.kodel.bedrock.BrAktorzy;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public class BrFrameMixin {
    @Inject(method = "extract", at = @At("HEAD"))
    private void koperlib$bedrockFrame(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        BrAktorzy.frame();
    }
}
