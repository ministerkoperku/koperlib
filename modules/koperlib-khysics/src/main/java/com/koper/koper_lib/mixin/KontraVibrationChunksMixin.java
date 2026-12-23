package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gameevent.vibrations.VibrationSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// a sculk sensor only takes a vibration in while the chunks around it tick. on a body its position is
// a grid address with no chunks at all, so every vibration waited there forever. a body's block
// entities tick only while the body is loaded, which is the same promise
@Mixin(VibrationSystem.Ticker.class)
public interface KontraVibrationChunksMixin {
    @Inject(method = "areAdjacentChunksTicking", at = @At("HEAD"), cancellable = true)
    private static void koperlib$bodyTicks(Level level, BlockPos listenerPos, CallbackInfoReturnable<Boolean> cir) {
        if (KontraGrid.inGridRegion(listenerPos)) cir.setReturnValue(true);
    }
}
