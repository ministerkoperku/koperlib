package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KenderCreateInteractionView;
import com.koper.koper_lib.compat.create.KoperCreateOutlineFrame;
import com.zurrtum.create.client.foundation.blockEntity.behaviour.ValueBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ValueBox.class, remap = false)
public abstract class KontraCreateContraptionValueBoxFrameMixin {
    @Inject(method = "<init>(Lnet/minecraft/network/chat/Component;Lnet/minecraft/world/phys/AABB;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)V", at = @At("RETURN"))
    private void koperlib$captureCellFrame(Component label, AABB box, BlockPos position, BlockState state, CallbackInfo ci) {
        ((KoperCreateOutlineFrame) this).koperlib$interactionFrame(KenderCreateInteractionView.frameFor(position));
    }
}
