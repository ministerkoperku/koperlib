package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.scope.KhysScope;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.particle.ParticleEngine;
import org.spongepowered.asm.mixin.Mixin;

// bubbles and drips check every tick that they are still in water, at a world cell. in a pool on a body
// that cell holds no water, so the bubbles of a bubble column died the tick they were born and only the
// pops at the top showed (owner). particle ticks see body water like an entity's fluid check does
@Environment(EnvType.CLIENT)
@Mixin(ParticleEngine.class)
public abstract class KontraParticleFluidMixin {
    @WrapMethod(method = "tick")
    private void koper$bodyWaterForParticles(Operation<Void> original) {
        try (var ignored = KhysScope.ENTITY_FLUID.enter()) {
            original.call();
        }
    }
}
