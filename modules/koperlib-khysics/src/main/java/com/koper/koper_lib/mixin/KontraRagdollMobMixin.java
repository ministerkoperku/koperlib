package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraRagdoll;
import net.minecraft.world.entity.Mob;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// a ragdolled mob thinks nothing and steers nothing; vanilla travel still flies and lands it
@Mixin(Mob.class)
public abstract class KontraRagdollMobMixin {
    @Inject(method = "serverAiStep", at = @At("HEAD"), cancellable = true)
    private void koperlib$limp(CallbackInfo ci) {
        Mob self = (Mob) (Object) this;
        if (!KontraRagdoll.isRagdolled(self)) return;
        self.xxa = 0f;
        self.zza = 0f;
        self.setJumping(false);
        ci.cancel();
    }
}
