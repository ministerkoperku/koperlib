package com.koper.koper_lib.kodel.mixin;

import com.koper.koper_lib.kodel.KodelPlayerAnim;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.FirstPersonHandsAndItemsRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.FirstPersonHandsAndItemsRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// first person from a player animation .kodel: both hands are drawn on the main hand's pass,
// the off hand's pass is skipped
@Mixin(FirstPersonHandsAndItemsRenderer.class)
public abstract class KodelPlayerAnimFirstPersonMixin {

    @Inject(method = "submitArmWithItem", at = @At("HEAD"), cancellable = true)
    private void koperlib$animatedFirstPerson(PlayerRenderState playerState, FirstPersonHandsAndItemsRenderState state, float frame,
                                             float xRot, InteractionHand hand, float swing, ItemStack stack, float equip,
                                             PoseStack pose, SubmitNodeCollector tasks, int light, CallbackInfo ci) {
        var avatar = playerState.avatarRenderState;
        var player = Minecraft.getInstance().player;
        if (avatar == null || player == null || state.isScoping) return;
        if (hand == InteractionHand.OFF_HAND) {
            if (KodelPlayerAnim.firstPersonActive()) ci.cancel();
            return;
        }
        var renderer = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(avatar);
        if (KodelPlayerAnim.drawFirstPerson(player, renderer.getModel(), avatar.skin.body().texturePath(), frame, pose, tasks, light))
            ci.cancel();
    }
}
