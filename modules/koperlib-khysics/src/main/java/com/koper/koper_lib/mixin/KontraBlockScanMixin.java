package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.blockscan.BlockScanUtils;
import net.minecraft.world.level.blockscan.BlockStateConsumer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Predicate;

// 26.3 scans boxes of blocks straight out of chunk sections (findBlocksIn): farmland looking for water,
// a beehive looking for a campfire, copper for its neighbours, vines, sculk, mushrooms, a painting for
// the wall behind it. none of that goes through getBlockState, so on a body every one of them saw
// nothing at all, and the scan loaded a chunk out at the grid addresses to see it. a box in the grid
// region is answered block by block through the level, which knows the body
@Mixin(BlockScanUtils.class)
public abstract class KontraBlockScanMixin {
    @Inject(method = "findBlocks", at = @At("HEAD"), cancellable = true)
    private static void koperlib$scanGrid(LevelReader level, BlockPos from, BlockPos to, Predicate<BlockState> predicate,
                                          BlockStateConsumer consumer, CallbackInfoReturnable<Boolean> cir) {
        if (!(level instanceof ServerLevel) || !KontraGrid.inGridRegion(from) || !KontraGrid.inGridRegion(to)) return;
        for (BlockPos pos : BlockPos.betweenClosed(from, to)) {
            BlockState state = level.getBlockState(pos);
            if (predicate.test(state) && consumer.apply(pos, state).shouldAbort()) {
                cir.setReturnValue(true);
                return;
            }
        }
        cir.setReturnValue(false);
    }
}
