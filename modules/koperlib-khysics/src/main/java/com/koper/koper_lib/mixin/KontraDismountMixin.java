package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraSeat;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// off a kontra seat on a moving body: the carry session already told the client where it stands on the
// body. vanilla's world-space teleport would land it where the client's (older) view of the body puts that
// world spot, blocks away on a fast plane. the server still moves there, the client gets no teleport
@Mixin(net.minecraft.world.entity.Entity.class)
public abstract class KontraDismountMixin {

    @Inject(method = "dismountTo", at = @At("HEAD"), cancellable = true)
    private void koper$carriedExit(double x, double y, double z, CallbackInfo ci) {
        if (!((Object)this instanceof ServerPlayer self) || !KontraSeat.CARRIED_EXIT.remove(self.getUUID())) return;
        self.setPos(x, y, z);
        ci.cancel();
    }
}
