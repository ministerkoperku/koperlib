package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KoperPhys;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

// Lithium replaces the blast's block search with traverseBlock, which reads chunk sections: bodies were TNT
// proof. the later priority lets these reach the method Lithium adds, require = 0 because a Lithium config
// can switch that mixin off, and then vanilla's search sees bodies by itself
@Mixin(value = ServerExplosion.class, priority = 1500)
public abstract class KontraLithiumExplosionMixin {
    @Shadow @Final private ServerLevel level;

    @ModifyExpressionValue(method = "traverseBlock", require = 0, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/chunk/LevelChunkSection;hasOnlyAir()Z"))
    private boolean koperlib$bodyInEmptySection(boolean onlyAir, @Local(argsOnly = true, ordinal = 0) int x,
                                                @Local(argsOnly = true, ordinal = 1) int y, @Local(argsOnly = true, ordinal = 2) int z) {
        return onlyAir && !KoperPhys.mayProjectAt(level, x, y, z);
    }

    @ModifyExpressionValue(method = "traverseBlock", require = 0, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/chunk/LevelChunkSection;getBlockState(III)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState koperlib$bodyBlock(BlockState state, @Local(argsOnly = true, ordinal = 0) int x,
                                          @Local(argsOnly = true, ordinal = 1) int y, @Local(argsOnly = true, ordinal = 2) int z) {
        return state.isAir() && KoperPhys.mayProjectAt(level, x, y, z) ? level.getBlockState(new BlockPos(x, y, z)) : state;
    }
}
