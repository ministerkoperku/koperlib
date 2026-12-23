package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KoperPhys;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;

// Lithium's rays read the chunk themselves: a body stopped neither a blast nor a line of sight, and a ray
// out at the grid anchors generated terrain there. those cells go through Level.getBlockState as in vanilla
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.lithium.common.world.BlockHitFactory")
public abstract class KontraLithiumRaycastMixin {
    @Shadow @Final protected Level level;

    @WrapMethod(method = "getBlock")
    private BlockState koperlib$bodyBlock(BlockPos pos, Operation<BlockState> original) {
        if (level instanceof ServerLevel server && (KontraGrid.inGridRegion(pos) || KoperPhys.mayProjectAt(server, pos)))
            return server.getBlockState(pos);
        return original.call(pos);
    }
}
