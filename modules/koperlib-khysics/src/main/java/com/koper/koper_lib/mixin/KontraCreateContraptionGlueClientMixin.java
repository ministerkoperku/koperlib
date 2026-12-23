package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KenderCreateInteractionView;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.zurrtum.create.client.content.contraptions.glue.SuperGlueSelectionHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = SuperGlueSelectionHandler.class, remap = false)
public abstract class KontraCreateContraptionGlueClientMixin {
    @Shadow private BlockPos firstPos;
    @Shadow public abstract void discard(LocalPlayer player);
    @Unique private KenderCreateInteractionView.Frame koperlib$selectionFrame;

    @WrapMethod(method = "tick")
    private void koperlib$ownedTick(Minecraft mc, Operation<Void> original) {
        KenderCreateInteractionView.targeted(mc, () -> {
            koperlib$validateSelection(mc);
            if (firstPos != null && koperlib$selectionFrame != null && KenderCreateInteractionView.current() == null) {
                if (!KenderCreateInteractionView.inFrame(mc, koperlib$selectionFrame, () -> original.call(mc))) discard(mc.player);
            } else original.call(mc);
            return null;
        });
        if (mc.player != null && firstPos == null
                && mc.player.getMainHandItem().getItem() instanceof com.zurrtum.create.content.contraptions.glue.SuperGlueItem)
            KenderCreateInteractionView.showBodyGlue(mc);
    }

    @WrapMethod(method = "onMouseInput")
    private boolean koperlib$ownedInput(Minecraft mc, boolean attack, Operation<Boolean> original) {
        return KenderCreateInteractionView.targeted(mc, () -> {
            koperlib$validateSelection(mc);
            BlockPos previous = firstPos;
            boolean result = original.call(mc, attack);
            BlockPos after = firstPos;
            com.koper.koper_lib.api.core.KoperRec.log("glue", () -> "client input attack=" + attack + " handled=" + result
                + " first " + previous + " -> " + after + " frame=" + KenderCreateInteractionView.current()
                + " hit=" + (mc.hitResult instanceof net.minecraft.world.phys.BlockHitResult h ? h.getBlockPos().toShortString() : "none")
                + " aim=" + com.koper.koper_lib.kender.KhysRecClientProbes.aim(mc));
            if (firstPos == null) koperlib$selectionFrame = null;
            else if (!java.util.Objects.equals(previous, firstPos)) koperlib$selectionFrame = KenderCreateInteractionView.current();
            return result;
        });
    }

    @Unique private void koperlib$validateSelection(Minecraft mc) {
        if (firstPos == null) return;
        boolean gone = koperlib$selectionFrame != null && (koperlib$selectionFrame.level() != mc.level
            || com.koper.koper_lib.kender.KenderClientState.getById(koperlib$selectionFrame.body()) == null);
        var current = KenderCreateInteractionView.current();
        boolean other = !java.util.Objects.equals(koperlib$selectionFrame, current)
            && (current != null || KenderCreateInteractionView.hasWorldTarget(mc));
        if (gone || other) {
            com.koper.koper_lib.api.core.KoperRec.log("glue", () -> "client drops selection " + firstPos + " gone=" + gone
                + " other=" + other + " frame=" + koperlib$selectionFrame + " current=" + current);
            discard(mc.player);
        }
    }

    @Inject(method = "discard", at = @At("RETURN"))
    private void koperlib$releaseSelectionFrame(LocalPlayer player, CallbackInfo ci) { koperlib$selectionFrame = null; }
}
