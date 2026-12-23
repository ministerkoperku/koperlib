package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.scope.KhysScope;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

// block-update packets read level.getBlockState — THROUGH the kontra projection overlay. any world
// change under a resting kontra (grass dying etc.) broadcast the KONTRA's block as the real state,
// the client chunk kept it forever = the phantom/shadow blocks left behind after launch. packets
// must carry what's actually stored in the chunk, never the overlay.
@Mixin(ChunkHolder.class)
public abstract class KontraChunkSendMixin {

    @WrapMethod(method = "broadcastChanges")
    private void koperlib$real(LevelChunk chunk, Operation<Void> original) {
        KhysScope.REAL_WORLD_LOOKUP.run(() -> original.call(chunk));
    }
}
