package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraTerrainLight;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelLightEngine.class)
abstract class KontraTerrainLightResetMixin {
    @Inject(method = "queueSectionData", at = @At("TAIL"))
    private void koperlib$sectionReceived(LightLayer layer, SectionPos section, DataLayer data, CallbackInfo ci) {
        KontraTerrainLight.sectionReceived((LevelLightEngine)(Object)this, layer, section);
    }

    @Inject(method = "runLightUpdates", at = @At("RETURN"))
    private void koperlib$applyTerrainSources(CallbackInfoReturnable<Integer> cir) {
        KontraTerrainLight.recheckReceivedSections((LevelLightEngine)(Object)this);
    }
}
