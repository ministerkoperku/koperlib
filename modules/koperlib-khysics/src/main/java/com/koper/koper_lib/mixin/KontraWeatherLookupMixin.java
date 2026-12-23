package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// rain on a kontra was the rain twenty million blocks away. fire burnout, cauldrons filling, farmland
// all asked the anchors. same move as the light: ask the world cell the block is over right now.
// the host heightmap does not know the body exists, so a deck with a roof still gets rained on
@Mixin(Level.class)
public abstract class KontraWeatherLookupMixin {
    @Inject(method = "precipitationAt", at = @At("HEAD"), cancellable = true)
    private void koperlib$gridPrecipitation(BlockPos pos, CallbackInfoReturnable<Biome.Precipitation> cir) {
        if (!((Object)this instanceof ServerLevel level)) return;
        BlockPos world = KontraGrid.hostCell(level, pos);
        if (world != null) cir.setReturnValue(level.precipitationAt(world));
    }
}
