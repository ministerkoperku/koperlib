package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperPhysicalTrains;
import com.zurrtum.create.AllHandle;
import com.zurrtum.create.infrastructure.packet.c2s.TrainRelocationPacket;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Create's handler wants a carriage entity to measure from, and a wreck has none
@Mixin(value = AllHandle.class, remap = false)
public abstract class KontraCreateContraptionWreckRelocationMixin {
    @Inject(method = "onTrainRelocation", at = @At("HEAD"), cancellable = true)
    private static void koperlib$wreck(ServerGamePacketListenerImpl listener, TrainRelocationPacket packet, CallbackInfo ci) {
        PacketUtils.ensureRunningOnSameThread(packet, listener, listener.player.level().getServer().packetProcessor());
        if (KoperPhysicalTrains.relocateWreck(listener.player, packet)) ci.cancel();
    }
}
