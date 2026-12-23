package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// the biome of a block on a kontra is the biome it is flying over, not whatever the generator would put
// at the anchors (temperature, freezing, fire burnout, crops all read it)
@Mixin(LevelReader.class)
public interface KontraBiomeLookupMixin {
    @Inject(method = "getBiome", at = @At("HEAD"), cancellable = true)
    private void koperlib$gridBiome(BlockPos pos, CallbackInfoReturnable<Holder<Biome>> cir) {
        if (!((Object)this instanceof ServerLevel level)) return;
        BlockPos world = KontraGrid.hostCell(level, pos);
        if (world != null) cir.setReturnValue(level.getBiome(world));
    }
}
