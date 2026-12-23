package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KhysSaveHold;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// a mod that replaces chunk saving altogether leaves these without a target: then it is vanilla's timing again
@Mixin(ChunkMap.class)
public abstract class KontraChunkHoldMixin {
    @Shadow @Final private ServerLevel level;

    @WrapOperation(method = "saveChunksEagerly", require = 0, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/level/ChunkMap;saveChunkIfNeeded(Lnet/minecraft/server/level/ChunkHolder;J)Z"))
    private boolean koper$waitForTheBodies(ChunkMap self, ChunkHolder holder, long now, Operation<Boolean> original) {
        return !KhysSaveHold.held(level, holder.getPos().pack()) && original.call(self, holder, now);
    }

    @Inject(method = "save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z", at = @At("HEAD"), require = 0)
    private void koper$bodiesFollow(ChunkAccess chunk, CallbackInfoReturnable<Boolean> cir) {
        KhysSaveHold.written(level, chunk.getPos().pack());
    }
}
