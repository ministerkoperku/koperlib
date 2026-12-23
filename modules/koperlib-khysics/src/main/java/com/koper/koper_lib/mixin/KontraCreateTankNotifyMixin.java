package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateGridNotify;
import com.koper.koper_lib.physics.KontraGrid;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.fluids.tank.FluidTankBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// a tank placed on a body reshaped itself in onPlace, then asked for the cell's real chunk to announce
// it. on a body that generated a world chunk out in the reserved region, one per tank, saved forever
@Mixin(FluidTankBlock.class)
public abstract class KontraCreateTankNotifyMixin {
    @WrapOperation(method = "onPlace", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunkAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private LevelChunk koperlib$noChunkForGridTank(Level level, BlockPos pos, Operation<LevelChunk> original) {
        return KoperCreateGridNotify.gridAt(level, pos) != null ? null : original.call(level, pos);
    }

    @WrapOperation(method = "onPlace", at = @At(value = "INVOKE",
            target = "Lcom/zurrtum/create/foundation/utility/BlockHelper;markAndNotifyBlock(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/block/state/BlockState;I)V"))
    private void koperlib$notifyGridTank(Level level, BlockPos pos, LevelChunk chunk, BlockState oldState,
            BlockState newState, int flags, Operation<Void> original) {
        KontraGrid grid = KoperCreateGridNotify.gridAt(level, pos);
        if (grid == null) original.call(level, pos, chunk, oldState, newState, flags);
        else KoperCreateGridNotify.notifyGrid(grid, level, pos, oldState, newState, flags);
    }
}
