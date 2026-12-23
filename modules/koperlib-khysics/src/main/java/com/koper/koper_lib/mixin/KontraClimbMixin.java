package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraClimb;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

// ladders, vines, scaffolding on a kontra. climbing asks the block in the entity's own cell, and on the
// client the world lookup deliberately never shows kontra blocks (they would bake into chunk meshes as
// ghosts), so a ladder on a plane was just a picture of a ladder. vanilla answers first; only its no is
// asked again against the bodies
@Mixin(LivingEntity.class)
public abstract class KontraClimbMixin {
    @Shadow private Optional<BlockPos> lastClimbablePos;

    @Inject(method = "onClimbable", at = @At("RETURN"), cancellable = true)
    private void koperlib$climbKontra(CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) return;
        LivingEntity self = (LivingEntity)(Object)this;
        if (self.isSpectator()) return;
        BlockPos pos = self.blockPosition();
        BlockState state = KontraClimb.climbableAt(self.level(), self.position(), pos);
        if (state == null) return;
        if (self.isFallFlying() && state.is(BlockTags.CAN_GLIDE_THROUGH)) return;
        lastClimbablePos = Optional.of(pos);
        cir.setReturnValue(true);
    }
}
