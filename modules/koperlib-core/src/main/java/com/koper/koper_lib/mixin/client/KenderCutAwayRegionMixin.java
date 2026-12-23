package com.koper.koper_lib.mixin.client;

import com.koper.koper_lib.api.render.KenderCutAway;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// the chunk mesher reads every block (and every neighbour it culls against) through this, see KenderCutAway
@Mixin(RenderSectionRegion.class)
public abstract class KenderCutAwayRegionMixin {
	@Inject(method = "getBlockState", at = @At("HEAD"), cancellable = true)
	private void koperlib$cutAway(BlockPos pos, CallbackInfoReturnable<BlockState> cir) {
		if (KenderCutAway.hidesBlock(pos.getX(), pos.getY(), pos.getZ())) cir.setReturnValue(Blocks.AIR.defaultBlockState());
	}
}
