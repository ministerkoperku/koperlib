package com.koper.koper_lib.mixin;

import com.koper.koper_lib.block.KoperBrainyBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// worldgen notes a block entity to make later for every EntityBlock it places. a pack block without a
// brain is one too and makes none, so each crate of a new chunk warned in the log when it was promoted
@Mixin(ChunkAccess.class)
public abstract class BrainlessBlockNbtMixin {
    @Inject(method = "setBlockEntityNbt", at = @At("HEAD"), cancellable = true)
    private void koperlib$noBrainNoNote(CompoundTag tag, CallbackInfo ci) {
        if (!((Object)this instanceof ProtoChunk chunk) || !"DUMMY".equals(tag.getStringOr("id", ""))) return;
        var state = chunk.getBlockState(new BlockPos(tag.getIntOr("x", 0), tag.getIntOr("y", 0), tag.getIntOr("z", 0)));
        if (state.getBlock() instanceof KoperBrainyBlock block && !block.brainy()) ci.cancel();
    }
}
