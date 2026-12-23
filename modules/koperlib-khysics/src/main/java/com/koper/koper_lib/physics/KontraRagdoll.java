package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperNetwork;
import com.koper.koper_lib.coremod.KoperCore;
import com.koper.koper_lib.network.KontraRagdollPayloads;
import com.koper.koper_lib.panama.KoperPhysBridge;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Ragdolls for any living entity, vanilla or modded. Each bone of the entity's
 * {@link KontraRagdollSkeleton} is a rigid body in the physics engine, hung from the trunk by a
 * limited ball joint, colliding with terrain and kontras. While ragdolled the entity follows its
 * trunk and its hitbox is the box around all bones. A survivor stands up with its normal hitbox
 * once the time is over and the bones have come to rest; a corpse stays a ragdoll until removed.
 */
public final class KontraRagdoll {
    private KontraRagdoll() {}

    /** Per-entity ragdoll slot, mixed into {@link Entity}. The box is relative to the entity position. */
    public interface Holder {
        AABB koperlib$ragdollBox();
        void koperlib$setRagdollBox(AABB relative);
    }

    private static final float SWING = 1.3f;
    private static final float KG_PER_CUBIC_BLOCK = 120f;
    private static final int BONE_FLOATS = 13;

    private static final class State {
        final LivingEntity entity;
        final long world, id;
        final net.minecraft.world.level.Level level;
        final KontraRagdollSkeleton skeleton;
        int minTicks, maxTicks, age;
        int step = Integer.MIN_VALUE;
        float[] last;
        State(LivingEntity entity, long world, long id, KontraRagdollSkeleton skeleton, int minTicks) {
            this.entity = entity; this.level = entity.level(); this.world = world; this.id = id; this.skeleton = skeleton; this.minTicks = minTicks;
        }
    }

    // server thread only
    private static final List<State> ACTIVE = new ArrayList<>();
    private static boolean warnedNoEngine;

    public static boolean isRagdolled(Entity e) { return ((Holder) e).koperlib$ragdollBox() != null; }

    /** The physical hitbox of a ragdolled entity at {@code position}, or null. */
    public static AABB box(Entity e, Vec3 position) {
        AABB rel = ((Holder) e).koperlib$ragdollBox();
        return rel == null ? null : rel.move(position);
    }

    public static void setBox(Entity e, AABB relative) { ((Holder) e).koperlib$setRagdollBox(relative); }

    /** Vanilla turns a living model by 180 - bodyRot degrees about Y. */
    public static Quaternionf standingYaw(float bodyRot) {
        return new Quaternionf().rotationY((float) Math.toRadians(180.0 - bodyRot));
    }

    private static State find(Entity e) {
        for (State s : ACTIVE) if (s.entity == e) return s;
        return null;
    }

    /** Returns the live ragdolled entity for a native ragdoll id in {@code world}, or null. */
    public static LivingEntity entityForRagdoll(long world, long ragdollId) {
        for (State s : ACTIVE) {
            if (s.world == world && s.id == ragdollId) return s.entity;
        }
        return null;
    }

    static boolean shouldStand(int age, int minimum, int maximum, boolean resting) {
        return age >= minimum && resting || age >= (maximum > 0 ? maximum : minimum * 3);
    }

    /**
     * Ragdolls {@code e} for at least {@code ticks}. Velocity in blocks per tick, spin in world
     * radians per tick. Returns false when the physics engine of that level has no ragdolls.
     */
    public static boolean start(LivingEntity e, int ticks, Vec3 velocity, Vec3 spin) {
        return start(e, ticks, velocity, spin, 0);
    }

    // A protected extreme impact has a hard recovery deadline, even while the bones are moving.
    static boolean start(LivingEntity e, int ticks, Vec3 velocity, Vec3 spin, int maxTicks) {
        if (!(e.level() instanceof ServerLevel level)) return false;
        Vec3 center = e.position().add(0, e.getBbHeight() * 0.5, 0);
        float[] vsc = {(float) velocity.x * 20, (float) velocity.y * 20, (float) velocity.z * 20,
                       (float) spin.x * 20, (float) spin.y * 20, (float) spin.z * 20,
                       (float) center.x, (float) center.y, (float) center.z};
        State s = find(e);
        if (s != null) {
            KoperPhysBridge.ragdollImpulse(s.world, s.id, vsc);
            s.minTicks = Math.max(s.minTicks, s.age + ticks);
            if (maxTicks <= 0) s.maxTicks = 0;
            else if (s.maxTicks > 0) s.maxTicks = Math.max(s.maxTicks, s.age + Math.max(ticks, maxTicks));
            return true;
        }
        long world = KoperPhys.getWorldHandle(level);
        KontraRagdollSkeleton skeleton = KontraRagdollSkeleton.forEntity(e);
        Quaternionf yaw = standingYaw(e.yBodyRot);
        Vec3 feet = e.position();
        List<KontraRagdollSkeleton.Bone> bones = skeleton.bones();
        double totalVolume = 0;
        for (var b : bones) totalVolume += 8.0 * b.half()[0] * b.half()[1] * b.half()[2];
        double totalMass = Math.max(5.0, Math.min(5000.0,
            KG_PER_CUBIC_BLOCK * e.getBbWidth() * e.getBbWidth() * e.getBbHeight()));
        float[] boneData = new float[bones.size() * 11];
        for (int i = 0; i < bones.size(); i++) {
            var b = bones.get(i);
            Vector3f c = yaw.transform(new Vector3f(b.center()[0], b.center()[1], b.center()[2]));
            double volume = 8.0 * b.half()[0] * b.half()[1] * b.half()[2];
            float mass = (float) (totalMass * (totalVolume > 1.0e-6 ? volume / totalVolume : 1.0 / bones.size()));
            float[] row = {b.half()[0], b.half()[1], b.half()[2],
                (float) (feet.x + c.x), (float) (feet.y + c.y), (float) (feet.z + c.z), yaw.x, yaw.y, yaw.z, yaw.w, mass};
            System.arraycopy(row, 0, boneData, i * 11, 11);
        }
        // every bone hangs from the trunk at its own pivot; all frames start with the same rotation
        float[] trunk = bones.get(0).center();
        float[] jointData = new float[(bones.size() - 1) * 9];
        for (int i = 1; i < bones.size(); i++) {
            float[] p = bones.get(i).pivot(), c = bones.get(i).center();
            float[] row = {0, i, p[0] - trunk[0], p[1] - trunk[1], p[2] - trunk[2], p[0] - c[0], p[1] - c[1], p[2] - c[2], SWING};
            System.arraycopy(row, 0, jointData, (i - 1) * 9, 9);
        }
        long id = KoperPhysBridge.spawnRagdoll(world, boneData, jointData, vsc);
        if (id < 0) {
            if (!warnedNoEngine) {
                warnedNoEngine = true;
                KoperCore.LOGGER.error("[KontraRagdoll] ragdolls do not work: the physics engine of {} has none (physicsBackend must be rapier)",
                    level.dimension().identifier());
            }
            return false;
        }
        if (e instanceof net.minecraft.world.entity.Mob mob) mob.getNavigation().stop();
        e.stopRiding();
        e.ejectPassengers();
        s = new State(e, world, id, skeleton, ticks);
        s.maxTicks = maxTicks > 0 ? Math.max(ticks, maxTicks) : 0;
        ACTIVE.add(s);
        // until the first snapshot the entity keeps its own box, frozen in place
        setBox(e, e.getBoundingBox().move(e.position().scale(-1)));
        return true;
    }

    public static void stop(LivingEntity e) {
        State s = find(e);
        if (s == null) return;
        ACTIVE.remove(s);
        stand(s);
    }

    private static void stand(State s) {
        KoperPhysBridge.destroyRagdoll(s.world, s.id);
        LivingEntity e = s.entity;
        setBox(e, null);
        e.setDeltaMovement(Vec3.ZERO);
        e.refreshDimensions();
        Vec3 at = freeStandingSpot(e, e.position());
        e.setPos(at);
        send(e, KontraRagdollPayloads.Pose.end(e.getId(), at));
    }

    // a body lying on the ground can sit a little in it, and a standing box is taller and narrower
    // than a lying one: rise until the standing box is clear, so nobody gets up with feet in a block
    private static Vec3 freeStandingSpot(LivingEntity e, Vec3 at) {
        for (int step = 0; step <= 40; step++) {
            Vec3 p = at.add(0, step / 16.0, 0);
            if (e.level().noCollision(e, e.getDimensions(e.getPose()).makeBoundingBox(p))) return p;
        }
        return at;
    }

    public static void tick(MinecraftServer server) {
        if (ACTIVE.isEmpty()) return;
        // the engine only steps and streams terrain for levels with kontras; ragdolls keep theirs alive
        Set<Long> fed = new HashSet<>();
        for (State s : ACTIVE) {
            if (!(s.level instanceof ServerLevel level) || !fed.add(s.world)) continue;
            if (KoperPhys.worldHandleIfKontras(level) > 0) continue;
            KoperPhysBridge.heartbeat(s.world);
            com.koper.koper_lib.physics.terrain.TerrainSlurper.pump(level, s.world);
        }
        for (var it = ACTIVE.iterator(); it.hasNext(); ) {
            State s = it.next();
            LivingEntity e = s.entity;
            // a removed entity and a dead player end here, and clients are told: a player respawns
            // with the same entity id, and poses of the old body would drag the new one back
            // a player keeps their entity through a portal, but these bones lie in the old level's physics
            if (e.isRemoved() || e.level() != s.level || (e instanceof ServerPlayer && !e.isAlive())) {
                it.remove();
                KoperPhysBridge.destroyRagdoll(s.world, s.id);
                setBox(e, null);
                e.refreshDimensions();
                send(e, KontraRagdollPayloads.Pose.end(e.getId(), e.position()));
                continue;
            }
            float[] state = KoperPhysBridge.ragdollState(s.world, s.id, s.skeleton.bones().size());
            e.setDeltaMovement(Vec3.ZERO);
            e.fallDistance = 0;
            // time is counted in physics steps, so a lagging or sprinting server cannot stand a body
            // up before the engine has moved it; a body asleep at rest still ages
            if (state == null) continue;
            int step = Float.floatToRawIntBits(state[state.length - 1]);
            if (step == s.step) continue;
            s.age += s.step == Integer.MIN_VALUE ? 1 : Math.max(1, Math.round((step - s.step) / 3f));
            s.step = step;
            s.last = state;
            follow(s, state);
            // a ragdoll torn apart (a car hit it hard, joints let go) had a hitbox blocks wide around
            // its scattered bones and shook trying to pull them back. it stands up whole instead
            float torn = tornBy(s, state);
            if (torn > TORN_SLACK) {
                KoperCore.LOGGER.error("[KontraRagdoll] ragdoll of {} at {} tore apart, a bone {} blocks past its joint; stood it up. hitbox was {}",
                    net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()), e.blockPosition().toShortString(),
                    String.format(java.util.Locale.ROOT, "%.2f", torn), e.getBoundingBox());
                it.remove();
                stand(s);
                continue;
            }
            if (!e.isAlive()) continue;
            boolean resting = maxSpeed(state) < 0.6f;
            if (shouldStand(s.age, s.minTicks, s.maxTicks, resting)) { it.remove(); stand(s); }
        }
    }

    public static void clearServer() {
        for (State s : ACTIVE) { KoperPhysBridge.destroyRagdoll(s.world, s.id); setBox(s.entity, null); }
        ACTIVE.clear();
    }

    // how far past the farthest its joint allows (trunk to pivot plus pivot to bone centre) a bone has gone
    private static final float TORN_SLACK = 1.0f;

    private static float tornBy(State s, float[] state) {
        List<KontraRagdollSkeleton.Bone> bones = s.skeleton.bones();
        float[] trunkRest = bones.get(0).center();
        float worst = 0f;
        for (int i = 1; i < bones.size(); i++) {
            float[] rest = bones.get(i).center(), pivot = bones.get(i).pivot();
            double restDistance = Math.sqrt(sq(pivot[0] - trunkRest[0]) + sq(pivot[1] - trunkRest[1]) + sq(pivot[2] - trunkRest[2]))
                + Math.sqrt(sq(rest[0] - pivot[0]) + sq(rest[1] - pivot[1]) + sq(rest[2] - pivot[2]));
            int o = i * BONE_FLOATS;
            double now = Math.sqrt(sq(state[o] - state[0]) + sq(state[o + 1] - state[1]) + sq(state[o + 2] - state[2]));
            worst = Math.max(worst, (float)(now - restDistance));
        }
        return worst;
    }

    private static double sq(double v) { return v * v; }

    private static float maxSpeed(float[] state) {
        float m = 0;
        for (int i = 0; i + BONE_FLOATS <= state.length; i += BONE_FLOATS) {
            float v = state[i + 7] * state[i + 7] + state[i + 8] * state[i + 8] + state[i + 9] * state[i + 9];
            m = Math.max(m, v);
        }
        return (float) Math.sqrt(m);
    }

    // the entity stands under its trunk, feet at the lowest bone corner; the hitbox spans every bone
    private static void follow(State s, float[] state) {
        LivingEntity e = s.entity;
        List<KontraRagdollSkeleton.Bone> bones = s.skeleton.bones();
        AABB box = null;
        float[] out = new float[bones.size() * 7];
        for (int i = 0; i < bones.size(); i++) {
            int o = i * BONE_FLOATS;
            Quaternionf q = new Quaternionf(state[o + 3], state[o + 4], state[o + 5], state[o + 6]);
            float[] h = bones.get(i).half();
            Vector3f ax = q.transform(new Vector3f(1, 0, 0)), ay = q.transform(new Vector3f(0, 1, 0)), az = q.transform(new Vector3f(0, 0, 1));
            double wx = Math.abs(ax.x) * h[0] + Math.abs(ay.x) * h[1] + Math.abs(az.x) * h[2];
            double wy = Math.abs(ax.y) * h[0] + Math.abs(ay.y) * h[1] + Math.abs(az.y) * h[2];
            double wz = Math.abs(ax.z) * h[0] + Math.abs(ay.z) * h[1] + Math.abs(az.z) * h[2];
            AABB b = new AABB(state[o] - wx, state[o + 1] - wy, state[o + 2] - wz, state[o] + wx, state[o + 1] + wy, state[o + 2] + wz);
            box = box == null ? b : box.minmax(b);
            System.arraycopy(state, o, out, i * 7, 7);
        }
        Vec3 at = new Vec3(state[0], box.minY, state[2]);
        AABB rel = box.move(at.scale(-1));
        setBox(e, rel);
        e.setPos(at);
        float[] trunkRest = bones.get(0).center();
        send(e, new KontraRagdollPayloads.Pose(e.getId(), true, s.step, bones.stream().map(KontraRagdollSkeleton.Bone::name).toList(),
            trunkRest, new float[] {(float) at.x, (float) at.y, (float) at.z},
            new float[] {(float) rel.minX, (float) rel.minY, (float) rel.minZ, (float) rel.maxX, (float) rel.maxY, (float) rel.maxZ}, out));
    }

    private static void send(LivingEntity e, KontraRagdollPayloads.Pose payload) {
        for (ServerPlayer p : PlayerLookup.tracking(e)) KoperNetwork.send(p, payload);
        if (e instanceof ServerPlayer self) KoperNetwork.send(self, payload);
    }
}
