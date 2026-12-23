package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraRagdoll;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// a ragdolled entity's hitbox is the box around its simulated body, not its standing size.
// the slot lives on the entity: makeBoundingBox runs in the constructor, before an id exists
@Mixin(Entity.class)
public abstract class KontraRagdollEntityMixin implements KontraRagdoll.Holder {
    @Unique
    private volatile AABB koperlib$ragdollBox;

    @Override public AABB koperlib$ragdollBox() { return koperlib$ragdollBox; }
    @Override public void koperlib$setRagdollBox(AABB relative) { koperlib$ragdollBox = relative; }

    @Inject(method = "makeBoundingBox(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/AABB;", at = @At("HEAD"), cancellable = true)
    private void koperlib$ragdollBox(Vec3 position, CallbackInfoReturnable<AABB> cir) {
        AABB rel = koperlib$ragdollBox;
        if (rel != null) cir.setReturnValue(rel.move(position));
    }
}
