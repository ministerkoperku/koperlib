package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.blockscan.FilteredSectionCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Predicate;

// the list-of-positions flavour of the 26.3 block scan, same story as KontraBlockScanMixin
@Mixin(FilteredSectionCache.class)
public abstract class KontraSectionCacheMixin {
    @Shadow @Final private LevelReader level;
    @Shadow @Final private Predicate<BlockState> statePredicate;

    @Inject(method = "getBlockState", at = @At("HEAD"), cancellable = true)
    private void koperlib$gridCell(BlockPos pos, CallbackInfoReturnable<BlockState> cir) {
        if (!(level instanceof ServerLevel) || !KontraGrid.inGridRegion(pos)) return;
        BlockState state = level.getBlockState(pos);
        cir.setReturnValue(statePredicate.test(state) ? state : null);
    }
}
