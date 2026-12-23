package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.scope.KhysScope;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(MultiPlayerGameMode.class)
public abstract class KontraClientWorldUseMixin {
    @WrapMethod(method = "performUseItemOn")
    private InteractionResult koperlib$predictStaticUse(LocalPlayer player, InteractionHand hand, BlockHitResult hit,
                                                         Operation<InteractionResult> original) {
        // Physics hits use KenderUsePayload; vanilla prediction only edits the real chunk.
        return KhysScope.CLIENT_BLOCK_LOOKUP_BYPASS.call(() -> original.call(player, hand, hit));
    }
}
