package com.koper.koper_lib.mixin;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Vanilla's fluid-through-ceiling drip, so body cells drip the way world cells do. */
@Mixin(ClientLevel.class)
public interface ClientLevelDripAccess {
    @Invoker("trySpawnDripParticles")
    void koperlib$trySpawnDripParticles(BlockPos pos, BlockState state, ParticleOptions dripParticle, boolean isTopSolid);
}
