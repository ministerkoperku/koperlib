package com.koper.koper_lib.kodel.mixin;

import com.koper.koper_lib.kodel.KodelPlayerAnim;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.HumanoidRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// a player animation .kodel moves the parts its clip keys, after vanilla has posed them all
@Mixin(HumanoidModel.class)
public abstract class KodelPlayerAnimMixin {

    @Inject(method = "setupAnim(Lnet/minecraft/client/renderer/entity/state/HumanoidRenderState;)V", at = @At("TAIL"))
    private void koperlib$playerAnimation(HumanoidRenderState state, CallbackInfo ci) {
        if (state instanceof AvatarRenderState avatar)
            KodelPlayerAnim.apply((HumanoidModel<?>) (Object) this, avatar);
    }
}
