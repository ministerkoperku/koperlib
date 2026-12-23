package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraCompatTrace;
import net.minecraft.network.protocol.Packet;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// compat tracer hook, see KontraCompatTrace
@Mixin(PlayerList.class)
public abstract class KontraTraceBroadcastMixin {
    // sounds, level events (block break effects, door sounds, ...) and anything else by distance
    @Inject(method = "broadcast", at = @At("HEAD"))
    private void koperlib$trace(Player except, double x, double y, double z, double dist,
                                ResourceKey<Level> dim, Packet<?> packet, CallbackInfo ci) {
        if (KontraCompatTrace.on && KontraCompatTrace.inRegion(z))
            KontraCompatTrace.hit("broadcast:" + packet.type().id().getPath(), x, y, z);
    }
}
