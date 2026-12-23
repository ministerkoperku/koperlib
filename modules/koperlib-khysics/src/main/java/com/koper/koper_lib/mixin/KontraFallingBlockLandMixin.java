package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraLanding;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// sand, gravel and anvils that come down on a body join it as a block, see KontraLanding
@Mixin(FallingBlockEntity.class)
public abstract class KontraFallingBlockLandMixin {
    @Shadow private BlockState blockState;
    @Shadow private boolean cancelDrop;
    @Shadow public CompoundTag blockData;

    @Inject(method = "tick", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/item/FallingBlockEntity;handlePortal()V", shift = At.Shift.AFTER), cancellable = true)
    private void koperlib$landOnBody(CallbackInfo ci) {
        FallingBlockEntity self = (FallingBlockEntity)(Object)this;
        // a block entity payload goes through vanilla's own landing, which knows how to restore it
        if (!(self.level() instanceof ServerLevel level) || !self.isAlive() || !self.onGround()
                || cancelDrop || blockData != null) return;
        if (KontraLanding.land(level, self, blockState) != KontraLanding.Result.LANDED) return;
        self.discard();
        ci.cancel();
    }
}
