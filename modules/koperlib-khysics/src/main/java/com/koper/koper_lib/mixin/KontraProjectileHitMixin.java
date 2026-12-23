package com.koper.koper_lib.mixin;

import com.koper.koper_lib.network.KontraMotionServer;
import com.koper.koper_lib.physics.KontraEntry;
import com.koper.koper_lib.physics.KontraGlue;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KontraSeat;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.query.KontraRay;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// the block's own reaction to a projectile (target, bell, chorus flower, pot, tnt) runs in the body's
// grid, with the hit in grid coordinates. in world coordinates a target read its strength from the
// fraction of a world position and timed its switch-off on a world cell the body had left by then
@Mixin(Projectile.class)
public abstract class KontraProjectileHitMixin {
    // arrows, snowballs, pearls, tridents, potions fired from a moving body inherit the body's
    // point velocity (linear + angular) at the shooter's eye, since vanilla's getKnownMovement is zero
    @Inject(method = "shootFromRotation", at = @At("TAIL"))
    private void koperlib$inheritBodyVelocity(Entity shooter, float xRot, float yRot, float zRot,
                                              float velocity, float inaccuracy, CallbackInfo ci) {
        Projectile self = (Projectile)(Object)this;
        if (self.level().isClientSide() || shooter == null) return;
        long bodyId = shooter.getVehicle() instanceof KontraSeat seat
            ? seat.kontraId()
            : KontraGlue.mind(shooter).deckId;
        if (bodyId == 0L) return;
        Vec3 carrierVel = KontraMotionServer.pointVelocity(bodyId, shooter.getEyePosition());
        if (carrierVel.lengthSqr() > 1.0e-6
                && Double.isFinite(carrierVel.x) && Double.isFinite(carrierVel.y) && Double.isFinite(carrierVel.z)) {
            self.setDeltaMovement(self.getDeltaMovement().add(carrierVel));
        }
    }

    @Inject(method = "onHitBlock", at = @At("HEAD"), cancellable = true)
    private void koperlib$hitBodyBlock(BlockHitResult hitResult, CallbackInfo ci) {
        Projectile self = (Projectile)(Object)this;
        if (self.level().isClientSide()) {
            // the client simulates the arrow too, and vanilla lets a block react on the client: a target does
            // setBlockAndUpdate at the hit's world cell. on a body that cell is not the body's block, so the
            // client wrote a real powered target into its own chunk and kept it as a ghost when the body moved
            // (owner 2026-11-14, target on a lift). the server answers for body blocks; skip the reaction here
            // The hit is not always a KontraRay.Hit: aiming a bow at a body block makes the client's
            // getBlockState answer that cell with the body's block (targeting overlay), so the arrow sees a
            // plain world hit. What decides it: the real chunk is empty there, so the block came from a body.
            if (hitResult instanceof KontraRay.Hit) { ci.cancel(); return; }
            var bypass = com.koper.koper_lib.physics.scope.KhysScope.CLIENT_BLOCK_LOOKUP_BYPASS.enter();
            boolean realAir;
            try { realAir = self.level().getBlockState(hitResult.getBlockPos()).isAir(); }
            finally { bypass.close(); }
            if (realAir) ci.cancel();
            return;
        }
        if (!(hitResult instanceof KontraRay.Hit hit) || !(self.level() instanceof ServerLevel level)) return;
        ci.cancel();
        KontraEntry data = KoperPhys.all().get(hit.kontraId());
        BlockState state = data != null ? data.blocks.get(hit.local()) : null;
        if (state == null) return;
        KontraGridContext.run(data.grid(hit.kontraId()), () -> state.onProjectileHit(level, state, hit.gridHit(), self));
    }
}
