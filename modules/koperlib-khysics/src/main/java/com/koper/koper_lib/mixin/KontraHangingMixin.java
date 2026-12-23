package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraHanging;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.BlockAttachedEntity;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// paintings, item frames and leash knots hung on a body ride it, see KontraHanging
@Mixin(BlockAttachedEntity.class)
public abstract class KontraHangingMixin implements KontraHanging.Holder {
    @Shadow protected BlockPos pos;
    @Shadow public abstract void dropItem(ServerLevel level, Entity causedBy);

    @Unique private KontraHanging.Hang koperlib$hang;
    // a body is restored at world start, a painting in a chunk next to spawn can tick a moment before it
    @Unique private int koperlib$waitedForBody;

    @Override public KontraHanging.Hang koperlib$hang() { return koperlib$hang; }
    @Override public void koperlib$hang(KontraHanging.Hang hang) { koperlib$hang = hang; }
    @Override public void koperlib$blockPos(BlockPos at) { pos = at; }

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void koperlib$rideBody(CallbackInfo ci) {
        KontraHanging.Hang hang = koperlib$hang;
        BlockAttachedEntity self = (BlockAttachedEntity)(Object)this;
        if (hang == null || !(self.level() instanceof ServerLevel level)) return;
        ci.cancel();
        KontraHanging.State state = KontraHanging.follow(self, hang);
        if (state == KontraHanging.State.HANGING) { koperlib$waitedForBody = 0; return; }
        if (state == KontraHanging.State.BODY_NOT_LOADED && ++koperlib$waitedForBody < 200) return;
        KontraHanging.release(self);
        self.discard();
        dropItem(level, null);
    }

    @Inject(method = "addAdditionalSaveData", at = @At("TAIL"))
    private void koperlib$saveHang(ValueOutput output, CallbackInfo ci) {
        if (koperlib$hang != null) KontraHanging.save(koperlib$hang, output);
    }

    @Inject(method = "readAdditionalSaveData", at = @At("TAIL"))
    private void koperlib$loadHang(ValueInput input, CallbackInfo ci) {
        KontraHanging.Hang loaded = KontraHanging.load(input);
        if (loaded != null) koperlib$hang = loaded;
    }
}
