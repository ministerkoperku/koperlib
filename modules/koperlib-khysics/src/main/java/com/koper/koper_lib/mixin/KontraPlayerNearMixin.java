package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// "is a player near this block" asked at a grid address is always no: nobody stands at the anchors.
// 26.3 gates fire on it, so fire on a ship never aged, spread or went out. measured from the cell the
// block is over now
@Mixin(ChunkMap.class)
public abstract class KontraPlayerNearMixin {
    @Shadow @Final ServerLevel level;
    @Shadow public abstract boolean anyPlayerCloseEnoughTo(BlockPos pos, int maxDistance);

    @Inject(method = "anyPlayerCloseEnoughTo", at = @At("HEAD"), cancellable = true)
    private void koperlib$gridPlayerNear(BlockPos pos, int maxDistance, CallbackInfoReturnable<Boolean> cir) {
        BlockPos world = KontraGrid.hostCell(level, pos);
        if (world != null) cir.setReturnValue(anyPlayerCloseEnoughTo(world, maxDistance));
    }
}
