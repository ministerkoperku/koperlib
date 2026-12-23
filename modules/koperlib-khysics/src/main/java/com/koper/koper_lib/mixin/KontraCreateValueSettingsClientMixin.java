package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KenderCreateInteractionView;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.zurrtum.create.client.foundation.blockEntity.ValueSettingsClient;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import com.zurrtum.create.foundation.blockEntity.behaviour.BehaviourType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ValueSettingsClient.class, remap = false)
public abstract class KontraCreateValueSettingsClientMixin {

    @Shadow public int interactHeldTicks;
    @Shadow public abstract void cancelInteraction();
    @Unique private KenderCreateInteractionView.Revision koperlib$revision;

    @Inject(method = "startInteractionWith", at = @At("RETURN"))
    private void koperlib$bindHeldRevision(BlockPos pos, BehaviourType<? extends com.zurrtum.create.api.behaviour.BlockEntityBehaviour<?>> type, InteractionHand hand, Direction face, CallbackInfo ci) {
        koperlib$revision = KenderCreateInteractionView.revision(Minecraft.getInstance(), pos, type);
    }

    @WrapMethod(method = "tick")
    private void koperlib$keepMovingValueBoxHeld(Minecraft mc, Operation<Void> original) {
        KenderCreateInteractionView.targeted(mc, () -> {
            if (koperlib$revision != null && !KenderCreateInteractionView.current(mc, koperlib$revision)) {
                cancelInteraction();
                koperlib$revision = null;
                return null;
            }
            original.call(mc);
            if (interactHeldTicks < 0) koperlib$revision = null;
            return null;
        });
    }
}
