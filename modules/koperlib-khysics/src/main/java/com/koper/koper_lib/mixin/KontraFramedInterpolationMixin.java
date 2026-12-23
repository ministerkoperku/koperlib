package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGlue;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionPath;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// a carried entity's position on the client comes from its body (KontraRideClient.placeFramed). vanilla's
// world-space packets lag a fast body by ticks; applied as well, they pulled the hitbox back behind the
// body every few ticks. the rotation still goes through, the position is kept for the release
@Mixin(Entity.class)
public abstract class KontraFramedInterpolationMixin {
    @Shadow public abstract void moveOrInterpolateTo(PositionPath position, float yRot, float xRot, boolean hasRotation);

    @Inject(method = "moveOrInterpolateTo(Lnet/minecraft/world/entity/PositionPath;FFZ)V", at = @At("HEAD"), cancellable = true)
    private void koper$holdWhileFramed(PositionPath position, float yRot, float xRot, boolean hasRotation, CallbackInfo ci) {
        Entity self = (Entity) (Object) this;
        if (position == null || !self.level().isClientSide() || !KontraGlue.CLIENT_FRAMED.test(self)) return;
        KontraGlue.CLIENT_VANILLA_TARGET.accept(self, position.endPosition());
        ci.cancel();
        if (hasRotation) moveOrInterpolateTo(null, yRot, xRot, true);
    }
}
