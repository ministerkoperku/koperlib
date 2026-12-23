package com.koper.koper_lib.kodel.mixin;

import com.koper.koper_lib.kodel.KodelPlayerAnim;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.layers.ItemInHandLayer;
import net.minecraft.client.renderer.entity.layers.RenderLayer;
import net.minecraft.client.renderer.entity.state.ArmedEntityRenderState;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// while a player animation with an item bone plays, a held .kodel item is drawn in that bone the way
// the Blockbench preview shows it; any other item keeps vanilla's hand and gets the bone's motion
@Mixin(ItemInHandLayer.class)
public abstract class KodelPlayerAnimItemMixin {

    @Inject(method = "submitArmWithItem", at = @At("HEAD"), cancellable = true)
    private void koperlib$itemInBone(ArmedEntityRenderState state, ItemStackRenderState item, ItemStack stack, HumanoidArm arm,
                                     PoseStack pose, SubmitNodeCollector tasks, int light, CallbackInfo ci) {
        if (!(state instanceof AvatarRenderState avatar)) return;
        if (((RenderLayer<?, ?>) (Object) this).getParentModel() instanceof HumanoidModel<?> model
                && KodelPlayerAnim.drawHeld(avatar, model, arm, stack, pose, tasks, light))
            ci.cancel();
    }

    @Inject(method = "submitArmWithItem", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/model/ArmedModel;translateToHand(Lnet/minecraft/client/renderer/entity/state/EntityRenderState;Lnet/minecraft/world/entity/HumanoidArm;Lcom/mojang/blaze3d/vertex/PoseStack;)V",
        shift = At.Shift.AFTER))
    private void koperlib$itemMotion(ArmedEntityRenderState state, ItemStackRenderState item, ItemStack stack, HumanoidArm arm,
                                     PoseStack pose, SubmitNodeCollector tasks, int light, CallbackInfo ci) {
        if (!(state instanceof AvatarRenderState avatar)) return;
        if (((RenderLayer<?, ?>) (Object) this).getParentModel() instanceof HumanoidModel<?> model)
            KodelPlayerAnim.heldItem(avatar, model, arm, pose);
    }

    @Inject(method = "submitArmWithItem", at = @At("RETURN"))
    private void koperlib$itemDone(ArmedEntityRenderState state, ItemStackRenderState item, ItemStack stack, HumanoidArm arm,
                                   PoseStack pose, SubmitNodeCollector tasks, int light, CallbackInfo ci) {
        KodelPlayerAnim.heldDone();
    }
}
