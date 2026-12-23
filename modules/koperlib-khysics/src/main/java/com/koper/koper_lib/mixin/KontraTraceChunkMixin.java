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
@Mixin(ServerChunkCache.class)
public abstract class KontraTraceChunkMixin {
    // a chunk created in the anchor region is the classic leak: terrain generated under a grid
    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
        at = @At("HEAD"))
    private void koperlib$traceChunk(int cx, int cz, ChunkStatus status, boolean create,
                                     CallbackInfoReturnable<ChunkAccess> cir) {
        if (KontraCompatTrace.on && create && KontraCompatTrace.inRegion(cz * 16.0))
            KontraCompatTrace.hit("chunk-create:" + status, cx * 16.0, 0, cz * 16.0);
    }
}
