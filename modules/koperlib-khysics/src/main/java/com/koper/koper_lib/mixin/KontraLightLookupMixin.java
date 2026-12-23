package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockAndLightGetter;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// a block on a kontra asking how bright it is used to ask the light engine at its grid address, out
// at the anchors where nothing is loaded: always dark. frosted ice never melted, crops never grew,
// grass never spread, everything light-gated behaved like a cave. every brightness read in 26.3 ends in
// these two, so the cell is moved to wherever the body has it in the world right now.
@Mixin(BlockAndLightGetter.class)
public interface KontraLightLookupMixin {
    @Inject(method = "getBrightness", at = @At("HEAD"), cancellable = true)
    private void koperlib$gridBrightness(LightLayer layer, BlockPos pos, CallbackInfoReturnable<Integer> cir) {
        BlockPos world = koperlib$worldCell(this, pos);
        if (world != null) cir.setReturnValue(((ServerLevel)(Object)this).getBrightness(layer, world));
    }

    @Inject(method = "getRawBrightness", at = @At("HEAD"), cancellable = true)
    private void koperlib$gridRawBrightness(BlockPos pos, int darkening, CallbackInfoReturnable<Integer> cir) {
        BlockPos world = koperlib$worldCell(this, pos);
        if (world != null) cir.setReturnValue(((ServerLevel)(Object)this).getRawBrightness(world, darkening));
    }

    private static BlockPos koperlib$worldCell(Object self, BlockPos pos) {
        return self instanceof ServerLevel level ? KontraGrid.hostCell(level, pos) : null;
    }
}
