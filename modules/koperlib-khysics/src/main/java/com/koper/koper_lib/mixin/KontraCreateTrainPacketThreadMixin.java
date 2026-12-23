package com.koper.koper_lib.mixin;

import com.zurrtum.create.AllHandle;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// these Create handlers run where the packet landed, the netty thread, and walk trains, players and
// block collisions from there. the body index refuses that read, so steering on a deck hits it first.
// same hop every other Create packet in this file already does.
@Mixin(value = AllHandle.class, remap = false)
public abstract class KontraCreateTrainPacketThreadMixin {
    @Inject(method = {"onClientMotion", "onControlsInput", "onTrainHUDUpdate", "onTrainRelocation", "onPlaceExtendedCurve",
        "onTrainEdit", "onScheduleEdit", "onTrainHonk", "onTrackGraphRequest"}, at = @At("HEAD"))
    private static void koperlib$serverThread(ServerGamePacketListenerImpl listener, @Coerce Packet packet, CallbackInfo ci) {
        PacketUtils.ensureRunningOnSameThread(packet, listener, listener.player.level().getServer().packetProcessor());
    }
}
