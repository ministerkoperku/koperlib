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
@Mixin(ServerLevel.class)
public abstract class KontraTraceLevelMixin {
    @Inject(method = "sendParticles(Lnet/minecraft/server/level/ServerPlayer;ZDDDLnet/minecraft/network/protocol/Packet;)Z",
        at = @At("HEAD"))
    private void koperlib$traceParticles(ServerPlayer player, boolean force, double x, double y, double z,
                                         Packet<?> packet, CallbackInfoReturnable<Boolean> cir) {
        if (KontraCompatTrace.on && KontraCompatTrace.inRegion(z)) KontraCompatTrace.hit("particles", x, y, z);
    }

    @Inject(method = "addFreshEntity", at = @At("RETURN"))
    private void koperlib$traceEntity(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (KontraCompatTrace.on && cir.getReturnValueZ() && KontraCompatTrace.inRegion(entity.getZ()))
            KontraCompatTrace.hit("spawn:" + net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()),
                entity.getX(), entity.getY(), entity.getZ());
    }

    @Inject(method = "explode", at = @At("HEAD"))
    private void koperlib$traceExplode(Entity source, net.minecraft.world.damagesource.DamageSource damage,
                                       net.minecraft.world.level.ExplosionDamageCalculator calc,
                                       double x, double y, double z, float power, boolean fire,
                                       Level.ExplosionInteraction interaction,
                                       net.minecraft.core.particles.ParticleOptions small,
                                       net.minecraft.core.particles.ParticleOptions large,
                                       net.minecraft.util.random.WeightedList<net.minecraft.core.particles.ExplosionParticleInfo> blocks,
                                       net.minecraft.core.Holder<net.minecraft.sounds.SoundEvent> sound, CallbackInfo ci) {
        if (KontraCompatTrace.on && KontraCompatTrace.inRegion(z)) KontraCompatTrace.hit("explode", x, y, z);
    }
}
