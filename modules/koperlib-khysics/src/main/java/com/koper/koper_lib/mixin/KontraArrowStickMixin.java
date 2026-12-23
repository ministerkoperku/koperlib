package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraStuck;
import com.koper.koper_lib.physics.query.KontraRay;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// an arrow in a body block stays in that block: same spot, same angle, wherever the body goes.
// vanilla only knows "the world block I am in changed, fall", which on a body meant hovering,
// twitching between stuck and falling every time the projection moved under it
@Mixin(AbstractArrow.class)
public abstract class KontraArrowStickMixin {
    @Shadow public int shakeTime;
    @Shadow protected int inGroundTime;
    @Shadow protected abstract void tickDespawn();
    @Shadow protected abstract void setInGround(boolean inGround);

    @Unique private KontraStuck.Stick koperlib$stick;

    @Inject(method = "onHitBlock", at = @At("TAIL"))
    private void koperlib$stickToBody(BlockHitResult hitResult, CallbackInfo ci) {
        AbstractArrow self = (AbstractArrow)(Object)this;
        if (self.level().isClientSide() || !(hitResult instanceof KontraRay.Hit hit) || !self.isAlive()) return;
        koperlib$stick = KontraStuck.attach(self, hit);
    }

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void koperlib$rideBody(CallbackInfo ci) {
        KontraStuck.Stick stick = koperlib$stick;
        if (stick == null) return;
        AbstractArrow self = (AbstractArrow)(Object)this;
        if (!KontraStuck.follow(self, stick)) {
            // the block it sat in is gone, or the whole body is: it drops like an arrow whose block was mined
            koperlib$stick = null;
            setInGround(false);
            return;
        }
        if (shakeTime > 0) shakeTime--;
        inGroundTime++;
        tickDespawn();
        ci.cancel();
    }
}
