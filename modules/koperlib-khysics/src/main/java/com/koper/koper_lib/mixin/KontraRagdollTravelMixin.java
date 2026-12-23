package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraRagdoll;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// the ragdoll body moves a ragdolled entity; its own movement must not fight it
@Mixin(LivingEntity.class)
public abstract class KontraRagdollTravelMixin {
    @Inject(method = "travel", at = @At("HEAD"), cancellable = true)
    private void koperlib$bodyMoves(Vec3 input, CallbackInfo ci) {
        if (KontraRagdoll.isRagdolled((LivingEntity) (Object) this)) ci.cancel();
    }
}
