package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraBeds;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// the server half of beds on kontras: reach, monster safety and respawn all measure from the bed's
// grid address in vanilla. the respawn point stays that address, so it follows the bed wherever the
// body has gone, and is resolved against the body's pose at the moment of respawn.
@Mixin(ServerPlayer.class)
public abstract class KontraBedRespawnMixin {
    @Inject(method = "isReachableBedBlock", at = @At("HEAD"), cancellable = true)
    private void koperlib$gridBedReach(BlockPos bed, CallbackInfoReturnable<Boolean> cir) {
        if (!KontraBeds.onGrid(bed)) return;
        ServerPlayer self = (ServerPlayer)(Object)this;
        Vec3 center = KontraBeds.bottomCenter(self.level(), bed);
        cir.setReturnValue(center != null
            && Math.abs(self.getX() - center.x) <= 3.0
            && Math.abs(self.getY() - center.y) <= 2.0
            && Math.abs(self.getZ() - center.z) <= 3.0);
    }

    // monsters are searched around the bed; around the grid address there are none, ever
    @Redirect(method = "startSleepInBed", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/phys/Vec3;atBottomCenterOf(Lnet/minecraft/core/Vec3i;)Lnet/minecraft/world/phys/Vec3;"),
        require = 0)
    private Vec3 koperlib$gridBedMonsterCheck(net.minecraft.core.Vec3i pos) {
        Vec3 vanilla = Vec3.atBottomCenterOf(pos);
        if (!(pos instanceof BlockPos bed) || !KontraBeds.onGrid(bed)) return vanilla;
        Vec3 world = KontraBeds.bottomCenter(((ServerPlayer)(Object)this).level(), bed);
        return world != null ? world : vanilla;
    }

    @Inject(method = "findRespawnPositionAndUseSpawnBlock", at = @At("RETURN"), cancellable = true)
    private void koperlib$gridBedRespawn(boolean consume, TeleportTransition.PostTeleportTransition post,
                                         CallbackInfoReturnable<TeleportTransition> cir) {
        ServerPlayer self = (ServerPlayer)(Object)this;
        ServerPlayer.RespawnConfig config = self.getRespawnConfig();
        TeleportTransition transition = cir.getReturnValue();
        if (config == null || transition == null || transition.missingRespawnBlock()) return;
        BlockPos bed = config.respawnData().pos();
        if (!KontraBeds.onGrid(bed) || !KontraBeds.onGrid(BlockPos.containing(transition.position()))) return;
        ServerLevel level = transition.newLevel();
        Vec3 world = KontraBeds.toWorld(level, bed, transition.position());
        if (world == null) {
            // the body is gone or not loaded: a grid-space respawn would drop the player into the void
            cir.setReturnValue(TeleportTransition.missingRespawnBlock(self, post));
            return;
        }
        Vec3 center = KontraBeds.bottomCenter(level, bed);
        TeleportTransition moved = transition.withPosition(world);
        if (center != null) moved = moved.withRotation(KontraBeds.yawLookingAt(world, center), transition.xRot());
        cir.setReturnValue(moved);
    }
}
