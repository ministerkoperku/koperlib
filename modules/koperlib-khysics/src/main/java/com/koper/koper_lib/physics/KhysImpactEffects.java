package com.koper.koper_lib.physics;

import com.koper.koper_lib.panama.KoperPhysBridge;
import com.koper.koper_lib.physics.koperer.PhysKoperer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HoneyBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BellBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.NoteBlockInstrument;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Vanilla-faithful collision feedback for physical bodies and ragdolls:
 * block impact sounds (from {@link SoundType}), soft-surface damping, impact dust particles,
 * water/lava splashes, vanilla block reactions (note blocks, bells, amethyst, anvils, slime,
 * honey, sculk vibrations), and hardness-scaled impact explosives (TNT, ragdolled creepers,
 * plus external mod hooks via {@link KoperPhysicsEvents#ON_BODY_IMPACT}).
 */
public final class KhysImpactEffects {

    private KhysImpactEffects() {}

    private static final int MAX_DRAIN = 64;
    private static final int SOUND_COOLDOWN_TICKS = 3;
    private static final int REACTION_COOLDOWN_TICKS = 4;
    private static final int SPLASH_COOLDOWN_TICKS = 10;

    private static final float MIN_SOUND_SPEED = 1.5f;
    private static final float HEAVY_SOUND_SPEED = 6.0f;
    private static final float MIN_PARTICLE_SPEED = 4.5f;
    private static final float MIN_SCULK_SPEED = 3.5f;
    private static final float TNT_PRIME_IMPACT = 11.0f;
    private static final float TNT_INSTANT_IMPACT = 15.0f;
    private static final float CREEPER_RAGDOLL_IMPACT = 10.0f;

    private static final Map<Long, Long> LAST_SOUND_TICK = new ConcurrentHashMap<>();
    private static final Map<Long, Long> LAST_REACTION_TICK = new ConcurrentHashMap<>();
    private static final Map<Long, Boolean> WAS_IN_WATER = new ConcurrentHashMap<>();
    private static final Map<Long, Boolean> WAS_IN_LAVA = new ConcurrentHashMap<>();
    private static final Map<Long, Long> LAST_SPLASH_TICK = new ConcurrentHashMap<>();
    private static final Map<Long, float[]> PREV_POS = new ConcurrentHashMap<>();

    public static void forgetBody(long id) {
        LAST_SOUND_TICK.remove(id);
        LAST_REACTION_TICK.remove(id);
        WAS_IN_WATER.remove(id);
        WAS_IN_LAVA.remove(id);
        LAST_SPLASH_TICK.remove(id);
        PREV_POS.remove(id);
    }

    public static void clear() {
        LAST_SOUND_TICK.clear();
        LAST_REACTION_TICK.clear();
        WAS_IN_WATER.clear();
        WAS_IN_LAVA.clear();
        LAST_SPLASH_TICK.clear();
        PREV_POS.clear();
    }

    /**
     * Drains collision impact events from all active physics worlds and dispatches
     * sounds, particles, block reactions, explosives, and external {@link KoperPhysicsEvents#ON_BODY_IMPACT} hooks.
     */
    public static void processImpacts(MinecraftServer server, Map<String, Long> worldHandles) {
        if (server == null || worldHandles.isEmpty()) return;
        KhysicsConfig cfg = KhysicsConfig.get();
        long tick = server.getTickCount();
        int maxSounds = Math.max(0, cfg.bodyImpactMaxSoundsPerTick);

        for (var whEntry : worldHandles.entrySet()) {
            long wh = whEntry.getValue();
            if (wh <= 0) continue;
            float[] raw = KoperPhysBridge.drainImpacts(wh, MAX_DRAIN);
            if (raw == null || raw.length < PhysKoperer.IMPACT_STRIDE) continue;

            ServerLevel level = KoperPhys.findLevel(server, whEntry.getKey());
            if (level == null) continue;

            int count = raw.length / PhysKoperer.IMPACT_STRIDE;
            List<KoperPhysicsEvents.BodyImpact> impacts = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int base = i * PhysKoperer.IMPACT_STRIDE;
                long bodyA = unpackLong(raw[base], raw[base + 1]);
                long bodyB = unpackLong(raw[base + 2], raw[base + 3]);
                Vec3 point = new Vec3(raw[base + 4], raw[base + 5], raw[base + 6]);
                Vec3 normal = new Vec3(raw[base + 7], raw[base + 8], raw[base + 9]);
                float impulse = raw[base + 10];
                float speed = raw[base + 11];
                if (!Float.isFinite(speed) || !Float.isFinite(impulse) || speed <= 0f) continue;

                KoperPhysicsEvents.BodyImpact impact = resolve(level, wh, bodyA, bodyB, point, normal, impulse, speed);
                if (impact != null) impacts.add(impact);
            }
            if (impacts.isEmpty()) continue;

            // strongest impacts get first claim on the per-tick sound and particle budget
            impacts.sort(Comparator.comparingDouble((KoperPhysicsEvents.BodyImpact e) -> e.speed()).reversed());

            int soundsPlayed = 0;
            int particlesSent = 0;
            for (var impact : impacts) {
                KoperPhysicsEvents.fireBodyImpact(impact);

                if (cfg.bodyImpactSounds && soundsPlayed < maxSounds && impact.speed() >= MIN_SOUND_SPEED) {
                    if (playImpactSound(impact, tick)) soundsPlayed++;
                }
                if (cfg.bodyImpactSounds && particlesSent < 6 && impact.speed() >= MIN_PARTICLE_SPEED) {
                    if (spawnImpactParticles(impact)) particlesSent++;
                }
                if (cfg.bodyImpactReactions) {
                    handleVanillaReactions(impact, tick);
                }
                if (cfg.bodyImpactExplosives) {
                    handleExplosives(impact);
                }
            }
        }
    }

    /**
     * Checks fast-moving awake bodies entering water or lava and emits vanilla splashes / hiss.
     */
    public static void tickSplashes(MinecraftServer server) {
        if (server == null || !KhysicsConfig.get().bodyImpactSounds) return;
        long tick = server.getTickCount();
        int splashes = 0;
        for (var entryPair : KoperPhys.all().entrySet()) {
            if (splashes >= 6) break;
            long id = entryPair.getKey();
            KontraEntry entry = entryPair.getValue();
            float[] pos = KoperPhys.getCachedPos(id);
            if (pos == null) continue;
            float[] prev = PREV_POS.get(id);
            if (prev == null) {
                PREV_POS.put(id, new float[]{pos[0], pos[1], pos[2]});
                continue;
            }
            float vx = (pos[0] - prev[0]) * 20f;
            float vy = (pos[1] - prev[1]) * 20f;
            float vz = (pos[2] - prev[2]) * 20f;
            prev[0] = pos[0]; prev[1] = pos[1]; prev[2] = pos[2];
            float speedSq = vx * vx + vy * vy + vz * vz;
            if (speedSq < 1.0f && !WAS_IN_WATER.getOrDefault(id, false) && !WAS_IN_LAVA.getOrDefault(id, false)) {
                continue;
            }
            ServerLevel level = KoperPhys.findLevel(server, entry.levelKey());
            if (level == null || level.players().isEmpty()) continue;

            BlockPos samplePos = BlockPos.containing(pos[0], pos[1] - Math.min(1.0f, entry.cachedRadius * 0.4f), pos[2]);
            FluidState fluid = KoperPhys.realBlockState(level, samplePos).getFluidState();
            boolean inWater = fluid.is(FluidTags.WATER);
            boolean inLava = fluid.is(FluidTags.LAVA);
            boolean prevWater = Boolean.TRUE.equals(WAS_IN_WATER.put(id, inWater));
            boolean prevLava = Boolean.TRUE.equals(WAS_IN_LAVA.put(id, inLava));

            float speed = (float) Math.sqrt(speedSq);
            Long last = LAST_SPLASH_TICK.get(id);
            boolean ready = last == null || tick - last >= SPLASH_COOLDOWN_TICKS;
            if (!ready) continue;

            if (inWater && !prevWater && speed >= 2.5f) {
                LAST_SPLASH_TICK.put(id, tick);
                splashes++;
                float vol = Math.min(1.0f, 0.25f + speed * 0.08f);
                float pitch = Math.clamp(1.1f - entry.cachedRadius * 0.04f + (level.getRandom().nextFloat() - 0.5f) * 0.15f, 0.65f, 1.3f);
                level.playSound(null, pos[0], pos[1], pos[2], SoundEvents.GENERIC_SPLASH, SoundSource.BLOCKS, vol, pitch);
                int count = Math.clamp((int) (4 + speed * 1.5f), 4, 24);
                double spread = Math.min(2.0, 0.3 + entry.cachedRadius * 0.35);
                level.sendParticles(ParticleTypes.SPLASH, pos[0], samplePos.getY() + 0.9, pos[2], count, spread, 0.2, spread, 0.15);
                level.sendParticles(ParticleTypes.BUBBLE_POP, pos[0], samplePos.getY() + 0.8, pos[2], Math.max(2, count / 3), spread, 0.1, spread, 0.08);
            } else if (inLava && !prevLava && speed >= 2.0f) {
                LAST_SPLASH_TICK.put(id, tick);
                splashes++;
                float vol = Math.min(0.9f, 0.3f + speed * 0.06f);
                level.playSound(null, pos[0], pos[1], pos[2], SoundEvents.LAVA_EXTINGUISH, SoundSource.BLOCKS, vol,
                    0.9f + level.getRandom().nextFloat() * 0.3f);
                level.sendParticles(ParticleTypes.LARGE_SMOKE, pos[0], samplePos.getY() + 0.9, pos[2], 8, 0.4, 0.2, 0.4, 0.04);
            }
        }
    }

    /**
     * Multiplies impact speed by a factor derived from the hit surface's hardness.
     * Soft cushions (wool, hay, slime, honey, beds, snow, moss, cobweb) absorb the blow;
     * hard rock/metal/obsidian amplify it so explosives detonate reliably on hard impacts.
     */
    public static float surfaceHardnessFactor(BlockState state, ServerLevel level, BlockPos pos) {
        if (state == null || state.isAir()) return 0.5f;
        if (isSoftCushion(state)) return 0.25f;
        float hardness = level != null && pos != null ? state.getDestroySpeed(level, pos) : 1.5f;
        return hardnessFactorFromDestroySpeed(hardness);
    }

    /** Pure math helper for unit tests and modders. */
    public static float hardnessFactorFromDestroySpeed(float destroySpeed) {
        if (destroySpeed < 0f) return 1.45f; // bedrock / unbreakable
        if (destroySpeed < 0.6f) return 0.65f; // dirt, sand, gravel, glass
        if (destroySpeed < 1.4f) return 0.85f; // planks, soft stone
        if (destroySpeed < 3.5f) return 1.05f; // stone, bricks, cobblestone
        if (destroySpeed < 10.0f) return 1.25f; // iron, deepslate, copper
        return 1.40f; // obsidian, netherite, ancient debris
    }

    public static float effectiveHardnessImpact(float speed, BlockState hitSurface, ServerLevel level, BlockPos hitPos) {
        return speed * surfaceHardnessFactor(hitSurface, level, hitPos);
    }

    public static boolean isSoftCushion(BlockState state) {
        if (state == null) return false;
        return state.is(BlockTags.WOOL)
            || state.is(BlockTags.WOOL_CARPETS)
            || state.is(Blocks.HAY_BLOCK)
            || state.is(Blocks.MOSS_BLOCK)
            || state.is(Blocks.SNOW_BLOCK)
            || state.is(Blocks.POWDER_SNOW)
            || state.is(Blocks.COBWEB)
            || state.getBlock() instanceof SlimeBlock
            || state.getBlock() instanceof HoneyBlock
            || state.getBlock() instanceof BedBlock;
    }

    public static boolean isSoundDamping(BlockState state) {
        if (state == null) return false;
        return state.is(BlockTags.WOOL)
            || state.is(BlockTags.WOOL_CARPETS)
            || state.is(Blocks.HAY_BLOCK)
            || state.is(Blocks.MOSS_BLOCK)
            || state.is(Blocks.SNOW_BLOCK)
            || state.getBlock() instanceof BedBlock;
    }

    private static KoperPhysicsEvents.BodyImpact resolve(
            ServerLevel level, long worldHandle,
            long bodyA, long bodyB, Vec3 point, Vec3 normal, float impulse, float speed) {
        BlockPos localA = null;
        BlockState stateA = null;
        LivingEntity ragdollA = null;

        if (bodyA > 0) {
            KontraEntry entryA = KoperPhys.all().get(bodyA);
            if (entryA != null) {
                localA = nearestBlock(bodyA, entryA, point.subtract(normal.scale(0.15)));
                if (localA != null) stateA = entryA.blocks.get(localA);
            }
        } else if (bodyA < 0) {
            ragdollA = KontraRagdoll.entityForRagdoll(worldHandle, -bodyA);
        }

        BlockPos posB = null;
        BlockState stateB = null;
        LivingEntity ragdollB = null;

        if (bodyB == 0) {
            posB = BlockPos.containing(point.add(normal.scale(0.15)));
            stateB = KoperPhys.realBlockState(level, posB);
            if (stateB.isAir()) {
                BlockPos deeper = BlockPos.containing(point.add(normal.scale(0.55)));
                BlockState deepState = KoperPhys.realBlockState(level, deeper);
                if (!deepState.isAir()) {
                    posB = deeper;
                    stateB = deepState;
                }
            }
        } else if (bodyB > 0) {
            KontraEntry entryB = KoperPhys.all().get(bodyB);
            if (entryB != null) {
                posB = nearestBlock(bodyB, entryB, point.add(normal.scale(0.15)));
                if (posB != null) stateB = entryB.blocks.get(posB);
            }
        } else {
            ragdollB = KontraRagdoll.entityForRagdoll(worldHandle, -bodyB);
        }

        if (stateA == null && stateB == null && ragdollA == null && ragdollB == null) return null;
        return new KoperPhysicsEvents.BodyImpact(
            level, bodyA, bodyB, point, normal, impulse, speed,
            localA, stateA, posB, stateB, ragdollA, ragdollB);
    }

    private static boolean playImpactSound(KoperPhysicsEvents.BodyImpact impact, long tick) {
        Long last = LAST_SOUND_TICK.get(impact.bodyA());
        if (last != null && tick - last < SOUND_COOLDOWN_TICKS) return false;

        BlockState primary = impact.stateA() != null && !impact.stateA().isAir() ? impact.stateA() : impact.stateB();
        if (primary == null || primary.isAir()) return false;

        LAST_SOUND_TICK.put(impact.bodyA(), tick);

        SoundType soundType = primary.getSoundType();
        SoundEvent sound = impact.speed() >= HEAVY_SOUND_SPEED ? soundType.getFallSound() : soundType.getHitSound();
        float baseVol = Math.clamp((impact.speed() - 1.0f) / 11.0f, 0.14f, 1.0f);
        if (isSoundDamping(impact.stateA()) || isSoundDamping(impact.stateB())) {
            baseVol *= 0.3f;
        }
        float volume = Math.clamp(baseVol * soundType.getVolume(), 0.05f, 1.2f);

        float massScale = 1.0f;
        if (impact.bodyA() > 0) {
            KontraEntry entry = KoperPhys.all().get(impact.bodyA());
            if (entry != null) {
                int blocks = entry.blocks.size();
                if (blocks > 16) massScale = 0.82f;
                else if (blocks > 4) massScale = 0.92f;
                else if (blocks == 1) massScale = 1.08f;
            }
        }
        float jitter = (impact.level().getRandom().nextFloat() - 0.5f) * 0.10f;
        float pitch = Math.clamp(soundType.getPitch() * massScale + jitter, 0.55f, 1.5f);

        Vec3 p = impact.worldPoint();
        impact.level().playSound(null, p.x, p.y, p.z, sound, SoundSource.BLOCKS, volume, pitch);
        return true;
    }

    private static boolean spawnImpactParticles(KoperPhysicsEvents.BodyImpact impact) {
        BlockState state = impact.stateB() != null && !impact.stateB().isAir() ? impact.stateB() : impact.stateA();
        if (state == null || state.isAir()) return false;
        int count = Math.clamp((int) ((impact.speed() - MIN_PARTICLE_SPEED) * 1.4f) + 3, 3, 12);
        Vec3 p = impact.worldPoint();
        impact.level().sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, state),
            p.x, p.y, p.z, count, 0.16, 0.10, 0.16, 0.09);
        return true;
    }

    private static void handleVanillaReactions(KoperPhysicsEvents.BodyImpact impact, long tick) {
        boolean woolDamped = (impact.stateA() != null && impact.stateA().is(BlockTags.WOOL))
            || (impact.stateB() != null && impact.stateB().is(BlockTags.WOOL));

        // sculk vibrations (both world sensors and body-mounted sensors via KontraVibes)
        if (!woolDamped && impact.speed() >= MIN_SCULK_SPEED) {
            BlockState ctxState = impact.stateA() != null ? impact.stateA() : impact.stateB();
            if (ctxState != null) {
                impact.level().gameEvent(GameEvent.HIT_GROUND, impact.worldPoint(), GameEvent.Context.of(ctxState));
            }
        }

        Long last = LAST_REACTION_TICK.get(impact.bodyA());
        if (last != null && tick - last < REACTION_COOLDOWN_TICKS) return;

        boolean reacted = false;
        if (impact.stateA() != null) {
            reacted |= reactBlock(impact.level(), impact.bodyA(), impact.localA(), impact.stateA(),
                impact.stateB(), impact.worldPoint(), impact.normal(), impact.speed());
        }
        if (impact.stateB() != null && impact.bodyB() > 0) {
            reacted |= reactBlock(impact.level(), impact.bodyB(), impact.posB(), impact.stateB(),
                impact.stateA(), impact.worldPoint(), impact.normal().scale(-1.0), impact.speed());
        }
        if (reacted) LAST_REACTION_TICK.put(impact.bodyA(), tick);
    }

    private static boolean reactBlock(
            ServerLevel level, long bodyId, BlockPos localPos, BlockState self,
            BlockState hitOther, Vec3 worldPoint, Vec3 normal, float speed) {
        if (self == null || self.isAir()) return false;

        // Note Block: plays its tuned note using the instrument of the block it hit!
        if (self.getBlock() instanceof NoteBlock && speed >= 1.5f) {
            int note = self.getValue(NoteBlock.NOTE);
            NoteBlockInstrument instrument = (hitOther != null && !hitOther.isAir())
                ? hitOther.instrument()
                : self.getValue(NoteBlock.INSTRUMENT);
            float pitch = (float) Math.pow(2.0, (note - 12) / 12.0);
            float volume = Math.clamp(0.6f + speed * 0.14f, 0.6f, 2.5f);
            level.playSound(null, worldPoint.x, worldPoint.y, worldPoint.z,
                instrument.getSoundEvent().value(), SoundSource.RECORDS, volume, pitch);
            level.sendParticles(ParticleTypes.NOTE,
                worldPoint.x, worldPoint.y + 0.6, worldPoint.z, 0, note / 24.0, 0.0, 0.0, 1.0);
            return true;
        }

        // Bell: rings and swings on impact
        if (self.getBlock() instanceof BellBlock && speed >= 1.8f) {
            float volume = Math.clamp(0.7f + speed * 0.12f, 0.7f, 2.0f);
            level.playSound(null, worldPoint.x, worldPoint.y, worldPoint.z,
                SoundEvents.BELL_BLOCK, SoundSource.BLOCKS, volume, 1.0f);
            if (bodyId > 0 && localPos != null) {
                KontraEntry entry = KoperPhys.all().get(bodyId);
                if (entry != null) {
                    BlockEntity be = entry.blockEntities.get(localPos);
                    if (be instanceof BellBlockEntity bell) {
                        Direction dir = Direction.getApproximateNearest(normal.x, normal.y, normal.z);
                        bell.onHit(dir);
                    }
                }
            }
            return true;
        }

        // Amethyst: crystalline chime
        if ((self.is(Blocks.AMETHYST_BLOCK) || self.getSoundType() == SoundType.AMETHYST
                || self.getSoundType() == SoundType.AMETHYST_CLUSTER) && speed >= 1.8f) {
            float volume = Math.clamp(0.35f + speed * 0.08f, 0.35f, 1.4f);
            float pitch = 0.6f + level.getRandom().nextFloat() * 1.1f;
            level.playSound(null, worldPoint.x, worldPoint.y, worldPoint.z,
                SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.BLOCKS, volume, pitch);
            return true;
        }

        // Anvil: heavy metallic clang on hard landing
        if (self.getBlock() instanceof AnvilBlock && speed >= 4.0f) {
            float volume = Math.clamp(0.45f + speed * 0.07f, 0.45f, 1.3f);
            level.playSound(null, worldPoint.x, worldPoint.y, worldPoint.z,
                SoundEvents.ANVIL_LAND, SoundSource.BLOCKS, volume, 0.9f + level.getRandom().nextFloat() * 0.15f);
            return true;
        }

        // Slime / Honey bounce & squelch
        if (self.getBlock() instanceof SlimeBlock && speed >= 2.2f) {
            level.playSound(null, worldPoint.x, worldPoint.y, worldPoint.z,
                SoundEvents.SLIME_BLOCK_FALL, SoundSource.BLOCKS, Math.min(1.0f, 0.35f + speed * 0.08f), 0.95f);
            return true;
        }
        if (self.getBlock() instanceof HoneyBlock && speed >= 2.2f) {
            level.playSound(null, worldPoint.x, worldPoint.y, worldPoint.z,
                SoundEvents.HONEY_BLOCK_SLIDE, SoundSource.BLOCKS, Math.min(1.0f, 0.35f + speed * 0.08f), 1.0f);
            return true;
        }

        return false;
    }

    private static void handleExplosives(KoperPhysicsEvents.BodyImpact impact) {
        // 1. Vanilla TNT on bodyA or bodyB
        if (impact.stateA() != null && impact.stateA().is(Blocks.TNT) && impact.bodyA() > 0 && impact.localA() != null) {
            float eff = effectiveHardnessImpact(impact.speed(), impact.stateB(), impact.level(), impact.posB());
            if (eff >= TNT_PRIME_IMPACT) {
                triggerTntImpact(impact.level(), impact.bodyA(), impact.localA(), impact.worldPoint(), eff >= TNT_INSTANT_IMPACT);
                return;
            }
        }
        if (impact.stateB() != null && impact.stateB().is(Blocks.TNT) && impact.bodyB() > 0 && impact.posB() != null) {
            float eff = effectiveHardnessImpact(impact.speed(), impact.stateA(), impact.level(), impact.localA());
            if (eff >= TNT_PRIME_IMPACT) {
                triggerTntImpact(impact.level(), impact.bodyB(), impact.posB(), impact.worldPoint(), eff >= TNT_INSTANT_IMPACT);
                return;
            }
        }

        // 2. Ragdolled Creeper slamming into terrain or a body
        if (impact.ragdollA() instanceof Creeper creeper && creeper.isAlive()) {
            float eff = effectiveHardnessImpact(impact.speed(), impact.stateB(), impact.level(), impact.posB());
            if (eff >= CREEPER_RAGDOLL_IMPACT) {
                detonateCreeper(impact.level(), creeper, impact.worldPoint());
            }
        } else if (impact.ragdollB() instanceof Creeper creeper && creeper.isAlive()) {
            float eff = effectiveHardnessImpact(impact.speed(), impact.stateA(), impact.level(), impact.localA());
            if (eff >= CREEPER_RAGDOLL_IMPACT) {
                detonateCreeper(impact.level(), creeper, impact.worldPoint());
            }
        }
    }

    private static void triggerTntImpact(ServerLevel level, long bodyId, BlockPos localPos, Vec3 at, boolean instant) {
        // a server that switched TNT off means this TNT too
        if (!level.getGameRules().get(GameRules.TNT_EXPLODES)) return;
        KontraEntry entry = KoperPhys.all().get(bodyId);
        if (entry == null || !entry.blocks.containsKey(localPos)) return;
        KontraGrid grid = entry.grid(bodyId);
        KontraGridContext.run(grid, () -> level.setBlock(grid.toGrid(localPos), Blocks.AIR.defaultBlockState(), 3));
        if (instant) {
            level.explode(null, at.x, at.y, at.z, 4.0f, Level.ExplosionInteraction.TNT);
        } else {
            PrimedTnt tnt = new PrimedTnt(level, at.x, at.y, at.z, null);
            tnt.setFuse(12);
            level.addFreshEntity(tnt);
            level.playSound(null, at.x, at.y, at.z, SoundEvents.TNT_PRIMED, SoundSource.BLOCKS, 1.0f, 1.0f);
        }
    }

    private static void detonateCreeper(ServerLevel level, Creeper creeper, Vec3 at) {
        float radius = creeper.isPowered() ? 6.0f : 3.0f;
        creeper.discard();
        level.explode(creeper, at.x, at.y, at.z, radius, Level.ExplosionInteraction.MOB);
    }

    private static BlockPos nearestBlock(long bodyId, KontraEntry entry, Vec3 worldPoint) {
        if (entry.blockOffsets.isEmpty()) return null;
        if (entry.blocks.size() == 1) {
            return entry.blocks.keySet().iterator().next();
        }
        float[] pos = KoperPhys.getCachedPos(bodyId);
        float[] rot = KoperPhys.getCachedRot(bodyId);
        if (pos == null || rot == null) return null;
        Quaternionf inv = new Quaternionf(rot[0], rot[1], rot[2], rot[3]).normalize().conjugate();
        Vector3f local = inv.transform(new Vector3f(
            (float) (worldPoint.x - pos[0]),
            (float) (worldPoint.y - pos[1]),
            (float) (worldPoint.z - pos[2])));

        // Fast path: derive local integer cell from the first block's offset shift
        var first = entry.blockOffsets.entrySet().iterator().next();
        float[] shift = first.getValue();
        int gx = Math.round(local.x + first.getKey().getX() - shift[0]);
        int gy = Math.round(local.y + first.getKey().getY() - shift[1]);
        int gz = Math.round(local.z + first.getKey().getZ() - shift[2]);
        BlockPos exact = new BlockPos(gx, gy, gz);
        if (entry.blocks.containsKey(exact)) return exact;

        // Check immediate 6 neighbors (contact point sits on a face boundary)
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (Direction d : Direction.values()) {
            BlockPos cand = exact.relative(d);
            float[] off = entry.blockOffsets.get(cand);
            if (off == null) continue;
            double dx = local.x - off[0], dy = local.y - off[1], dz = local.z - off[2];
            double d2 = dx * dx + dy * dy + dz * dz;
            if (d2 < bestDistSq) {
                bestDistSq = d2;
                best = cand;
            }
        }
        return best;
    }

    private static long unpackLong(float lo, float hi) {
        return ((long) Float.floatToRawIntBits(lo) & 0xFFFFFFFFL)
            | (((long) Float.floatToRawIntBits(hi) & 0xFFFFFFFFL) << 32);
    }
}
