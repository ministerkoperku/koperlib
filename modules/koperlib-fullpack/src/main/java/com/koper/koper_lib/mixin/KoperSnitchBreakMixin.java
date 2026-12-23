package com.koper.koper_lib.mixin;

import com.koper.koper_lib.scripting.KoperSnitch;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// player:before_break. returning false here is the same path as a protected spawn block:
// vanilla resends the real block, so the client's predicted break snaps back
@Mixin(ServerPlayerGameMode.class)
public abstract class KoperSnitchBreakMixin {
    @Shadow protected ServerLevel level;
    @Shadow @Final protected ServerPlayer player;

    @Inject(method = "destroyBlock", at = @At("HEAD"), cancellable = true)
    private void koperlib$askBreak(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        var key = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock());
        if (key == null) return;
        if (KoperSnitch.ask(player, KoperSnitch.BEFORE_BREAK, "id", key.toString(),
                "x", String.valueOf(pos.getX()), "y", String.valueOf(pos.getY()), "z", String.valueOf(pos.getZ())))
            cir.setReturnValue(false);
    }
}
