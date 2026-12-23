package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateContraptions;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// Create already drops ordinary move packets for controlled children (moveOrInterpolateTo is empty);
// the position sync packet still snapped them, old position included, to the server's world spot.
// on a turning body that put xo 60+ blocks off for a tick: the child got culled and its lerp exploded.
// a child bound to a body takes its position from its grid anchor, never from the server's world copy
@Mixin(ClientPacketListener.class)
public abstract class KontraCreateContraptionSyncClientMixin {
    @WrapOperation(method = "handleEntityPositionSync", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/Entity;snapTo(Lnet/minecraft/world/phys/Vec3;FF)V"))
    private void koperlib$keepBoundChild(Entity entity, Vec3 pos, float yRot, float xRot, Operation<Void> original) {
        if (KoperCreateContraptions.inParentFrame(entity)) return;
        original.call(entity, pos, yRot, xRot);
    }
}
