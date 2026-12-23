package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KenderCreateInteractionView;
import com.koper.koper_lib.compat.create.KoperCreateOutlineFrame;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import com.zurrtum.create.client.catnip.outliner.Outline;
import com.zurrtum.create.client.catnip.outliner.Outliner;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = Outliner.class, remap = false)
public abstract class KontraCreateContraptionOutlinerViewMixin {
    @Inject(method = {"showAABB(Ljava/lang/Object;Lnet/minecraft/world/phys/AABB;)Lcom/zurrtum/create/client/catnip/outliner/Outline$OutlineParams;",
        "chaseAABB"}, at = @At("RETURN"))
    private void koperlib$refreshBoxFrame(Object slot, AABB bounds, CallbackInfoReturnable<Outline.OutlineParams> cir) {
        koperlib$boxFrame(slot, bounds);
    }

    @Inject(method = "showAABB(Ljava/lang/Object;Lnet/minecraft/world/phys/AABB;I)Lcom/zurrtum/create/client/catnip/outliner/Outline$OutlineParams;", at = @At("RETURN"))
    private void koperlib$refreshTimedBoxFrame(Object slot, AABB bounds, int ticks, CallbackInfoReturnable<Outline.OutlineParams> cir) {
        koperlib$boxFrame(slot, bounds);
    }

    @org.spongepowered.asm.mixin.Unique
    private void koperlib$boxFrame(Object slot, AABB bounds) {
        var frame = KenderCreateInteractionView.frameFor(BlockPos.containing(bounds.getCenter()));
        var entry = ((Outliner) (Object) this).getOutlines().get(slot);
        if (entry != null) ((KoperCreateOutlineFrame) entry.getOutline()).koperlib$interactionFrame(frame);
    }

    @Inject(method = "showCluster", at = @At("RETURN"))
    private void koperlib$refreshClusterFrame(Object slot, Iterable<BlockPos> blocks, CallbackInfoReturnable<Outline.OutlineParams> cir) {
        var iterator = blocks.iterator();
        var frame = iterator.hasNext() ? KenderCreateInteractionView.frameFor(iterator.next()) : null;
        var entry = ((Outliner) (Object) this).getOutlines().get(slot);
        if (entry != null) ((KoperCreateOutlineFrame) entry.getOutline()).koperlib$interactionFrame(frame);
    }

    @WrapOperation(method = "lambda$submitOutlines$0", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/client/catnip/outliner/Outline;submit(Lnet/minecraft/client/Minecraft;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/world/phys/Vec3;F)V"))
    private static void koperlib$drawOwnedOutline(Outline outline, Minecraft mc, PoseStack pose,
            SubmitNodeCollector collector, Vec3 camera, float partialTick, Operation<Void> original) {
        var frame = ((KoperCreateOutlineFrame) outline).koperlib$interactionFrame();
        KenderCreateInteractionView.outline(frame, mc, pose, camera,
            localCamera -> original.call(outline, mc, pose, collector, localCamera, partialTick));
    }
}
