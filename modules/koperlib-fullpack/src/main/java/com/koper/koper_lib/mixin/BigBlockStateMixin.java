package com.koper.koper_lib.mixin;

import com.koper.koper_lib.api.bigblock.KoperBigBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.PushReaction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// big blocks lay out and take away their parts here rather than in each block class, so a block
// registered in Java, one from a pack and one set by a command all behave the same
@Mixin(BlockBehaviour.BlockStateBase.class)
public abstract class BigBlockStateMixin {
    @Shadow protected abstract BlockState asState();

    @Inject(method = "onPlace", at = @At("TAIL"))
    private void koperlib$bigBlockPlaced(Level level, BlockPos pos, BlockState oldState, boolean movedByPiston, CallbackInfo ci) {
        BlockState state = asState();
        if (KoperBigBlocks.isBig(state)) KoperBigBlocks.placed(level, pos, state, oldState);
    }

    @Inject(method = "affectNeighborsAfterRemoval", at = @At("HEAD"))
    private void koperlib$bigBlockRemoved(ServerLevel level, BlockPos pos, boolean movedByPiston, CallbackInfo ci) {
        BlockState state = asState();
        if (KoperBigBlocks.isBig(state)) KoperBigBlocks.removed(level, pos, state);
    }

    // a piston would move the main block away from its parts
    @Inject(method = "getPistonPushReaction", at = @At("RETURN"), cancellable = true)
    private void koperlib$bigBlockStays(CallbackInfoReturnable<PushReaction> cir) {
        if (KoperBigBlocks.isBig(asState())) cir.setReturnValue(PushReaction.IMMOVEABLE);
    }
}
