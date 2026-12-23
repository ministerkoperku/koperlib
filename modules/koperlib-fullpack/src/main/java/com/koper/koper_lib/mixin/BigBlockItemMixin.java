package com.koper.koper_lib.mixin;

import com.koper.koper_lib.api.bigblock.KoperBigBlocks;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// a big block only goes down where every cell its model reaches is free
@Mixin(BlockItem.class)
public abstract class BigBlockItemMixin {
    @Inject(method = "canPlace", at = @At("RETURN"), cancellable = true)
    private void koperlib$bigBlockRoom(BlockPlaceContext context, BlockState state, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && KoperBigBlocks.isBig(state)
                && !KoperBigBlocks.canPlace(context.getLevel(), context.getClickedPos(), state))
            cir.setReturnValue(false);
    }
}
