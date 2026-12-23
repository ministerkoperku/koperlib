package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraRagdollClient;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// a ragdolled player has no control until the server stands them back up
@Mixin(KeyboardInput.class)
public abstract class KontraRagdollInputMixin extends ClientInput {
    @Inject(method = "tick", at = @At("TAIL"))
    private void koperlib$limp(CallbackInfo ci) {
        if (!KontraRagdollClient.localRagdolled()) return;
        this.keyPresses = Input.EMPTY;
        this.moveVector = Vec2.ZERO;
    }
}
