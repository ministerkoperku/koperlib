package com.koper.koper_lib.mixin;

import com.koper.koper_lib.api.attachment.KoperPlaceRedirect;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BlockItem.class)
public abstract class KoperPlaceRedirectMixin {

    // the aimed cell is taken: a block with a redirect rule goes to the first free cell it offers
    @ModifyVariable(method = "place", at = @At("HEAD"), argsOnly = true)
    private BlockPlaceContext koperlib$redirect(BlockPlaceContext context) {
        KoperPlaceRedirect.clear();
        if (context.canPlace()) return context;
        BlockItem item = (BlockItem) (Object) this;
        BlockState wanted = item.getBlock().getStateForPlacement(context);
        KoperPlaceRedirect.Redirect to = KoperPlaceRedirect.find(context, wanted);
        if (to == null) return context;
        KoperPlaceRedirect.force(to);
        // the free cell itself as the hit block: it is replaceable, so the placement goes into it
        BlockHitResult hit = new BlockHitResult(context.getClickLocation(), context.getClickedFace(), to.pos(), false);
        return new BlockPlaceContext(context.getLevel(), context.getPlayer(), context.getHand(), context.getItemInHand(), hit) {};
    }

    @Inject(method = "getPlacementState", at = @At("HEAD"), cancellable = true)
    private void koperlib$forcedState(BlockPlaceContext context, CallbackInfoReturnable<BlockState> cir) {
        BlockState forced = KoperPlaceRedirect.forced(context.getClickedPos());
        if (forced != null) cir.setReturnValue(forced);
    }

    @Inject(method = "place", at = @At("RETURN"))
    private void koperlib$clear(BlockPlaceContext context, CallbackInfoReturnable<InteractionResult> cir) {
        KoperPlaceRedirect.clear();
    }
}
