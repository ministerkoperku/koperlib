package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KenderCreateInteractionView;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.zurrtum.create.client.foundation.blockEntity.behaviour.filtering.FilteringRenderer;
import com.zurrtum.create.client.foundation.blockEntity.behaviour.scrollValue.ScrollValueRenderer;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = {ScrollValueRenderer.class, FilteringRenderer.class}, remap = false)
public abstract class KontraCreateContraptionInteractionTicksMixin {
    @WrapMethod(method = "tick")
    private static void koperlib$ownedInteractionView(Minecraft mc, Operation<Void> original) {
        KenderCreateInteractionView.targeted(mc, () -> { original.call(mc); return null; });
    }
}
