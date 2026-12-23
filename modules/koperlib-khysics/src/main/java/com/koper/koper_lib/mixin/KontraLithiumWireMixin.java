package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.RedstoneWireEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;

// Lithium sums a wire's power from the chunk's own blocks. on a body, or right next to one, that is empty
// ground and the wire stayed dark: there it is vanilla's sum, which asks the level and its signal hooks
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.lithium.common.block.redstone.RedstoneWirePowerCalculations")
public abstract class KontraLithiumWireMixin {
    @WrapMethod(method = "getNeighborSignal")
    private static int koperlib$bodyWire(Block wire, RedstoneWireEvaluator evaluator, Level level, BlockPos pos,
                                         boolean skipBlocks, boolean skipWires, Operation<Integer> original) {
        if (!(level instanceof ServerLevel server) || KontraGridContext.active() == null
                && !KontraGrid.inGridRegion(pos) && !KoperPhys.anyPhysicalAround(server, pos))
            return original.call(wire, evaluator, level, pos, skipBlocks, skipWires);
        int power = 0;
        if (!skipBlocks) {
            var signal = (KontraWireSignalAccess) wire;
            signal.koperlib$setShouldSignal(false);
            try { power = level.getBestNeighborSignal(pos); }
            finally { signal.koperlib$setShouldSignal(true); }
        }
        return !skipWires && power < 15 ? Math.max(power, koperlib$wirePower(wire, level, pos)) : power;
    }

    // RedstoneWireEvaluator.getIncomingWireSignal, which Lithium has replaced by the method above
    @Unique
    private static int koperlib$wirePower(Block wire, Level level, BlockPos pos) {
        BlockPos above = pos.above();
        int strongest = 0;
        for (Direction side : Direction.Plane.HORIZONTAL) {
            BlockPos next = pos.relative(side);
            BlockState state = level.getBlockState(next);
            strongest = Math.max(strongest, koperlib$power(wire, state));
            if (!state.isRedstoneConductor(level, next))
                strongest = Math.max(strongest, koperlib$power(wire, level.getBlockState(next.below())));
            else if (!level.getBlockState(above).isRedstoneConductor(level, above))
                strongest = Math.max(strongest, koperlib$power(wire, level.getBlockState(next.above())));
        }
        return Math.max(0, strongest - 1);
    }

    @Unique
    private static int koperlib$power(Block wire, BlockState state) {
        return state.is(wire) ? state.getValue(RedstoneWireBlock.POWER) : 0;
    }
}
