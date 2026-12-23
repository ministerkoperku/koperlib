package com.koper.koper_lib.physics;

import com.koper.koper_lib.network.KontraMotionServer;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

// a kontra that shoves a living entity at speed hits it: damage grows with the closing speed of
// the touching point (so spinning parts hit too), the entity is thrown along, and if it lives it
// ragdolls. mobs are measured in the server solve; the local player's solve runs on the client,
// so the client only names the kontra and the server measures the hit itself.
public final class KontraImpact {
    private KontraImpact() {}

    public static final ResourceKey<DamageType> DAMAGE = ResourceKey.create(Registries.DAMAGE_TYPE,
        Identifier.fromNamespaceAndPath("koper_lib", "kontra_impact"));

    /** Set by the client entrypoint: reports pushes on the local player. */
    public static volatile BiConsumer<Entity, Long> CLIENT_REPORT = null;

    private static final int COOLDOWN_TICKS = 10;
    private static final Map<UUID, Long> LAST_HIT = new ConcurrentHashMap<>();

    /** Called by the collide redirect with the kontra that shoved {@code self} this move. */
    public static void pushed(Entity self, long kontraId) {
        if (kontraId == 0L || !KhysicsConfig.get().kontraImpacts) return;
        if (self.level().isClientSide()) {
            BiConsumer<Entity, Long> report = CLIENT_REPORT;
            if (report != null && self instanceof Player) report.accept(self, kontraId);
            return;
        }
        // server players move by client packets; their hits arrive as reports
        if (self instanceof LivingEntity living && !(self instanceof Player)) hit(living, kontraId);
    }

    public static void reported(ServerPlayer player, long kontraId) {
        if (!KhysicsConfig.get().kontraImpacts || player.isSpectator()) return;
        var entry = KoperPhys.all().get(kontraId);
        if (entry == null || !entry.levelKey().equals(KoperPhys.levelKey((ServerLevel) player.level()))) return;
        float[] pos = KoperPhys.cachedPos(kontraId);
        // the report only names a kontra; it must be near enough to have touched the player
        if (pos == null) return;
        double d2 = player.position().distanceToSqr(pos[0], pos[1], pos[2]);
        if (d2 > 256.0 && d2 > reach(entry)) return;
        hit(player, kontraId);
    }

    private static double reach(KontraEntry entry) {
        double far = 0;
        for (var local : entry.blocks.keySet()) far = Math.max(far, local.distSqr(net.minecraft.core.BlockPos.ZERO));
        double r = Math.sqrt(far) + 4.0;
        return r * r;
    }

    static void hit(LivingEntity e, long kontraId) {
        if (!(e.level() instanceof ServerLevel level) || !e.isAlive() || e.isPassenger() || KontraRagdoll.isRagdolled(e)) return;
        long deck = KontraGlue.mind(e).deckId;
        if (deck == kontraId) return;
        Vec3 center = e.position().add(0, e.getBbHeight() * 0.5, 0);
        Vec3 v = KontraMotionServer.pointVelocity(kontraId, center);
        if (deck != 0L) v = v.subtract(KontraMotionServer.pointVelocity(deck, center));
        applyImpact(e, v);
    }

    static void applyImpact(LivingEntity e, Vec3 v) {
        if (!(e.level() instanceof ServerLevel level) || !e.isAlive() || e.isPassenger() || KontraRagdoll.isRagdolled(e)) return;
        long now = level.getGameTime();
        Long last = LAST_HIT.get(e.getUUID());
        if (last != null && now - last < COOLDOWN_TICKS) return;
        KhysicsConfig cfg = KhysicsConfig.get();
        double speed = v.length() * 20.0;
        if (!Double.isFinite(speed) || speed < cfg.kontraImpactMinSpeed) return;
        LAST_HIT.put(e.getUUID(), now);

        int blastLevels = blastProtection(e);
        float damage = KontraImpactBalance.damage(speed, cfg.kontraImpactMinSpeed, cfg.kontraImpactDamagePerSpeed);
        if (damage > 0f) e.hurtServer(level, new DamageSource(level.registryAccess()
            .lookupOrThrow(Registries.DAMAGE_TYPE).getOrThrow(DAMAGE)), damage);

        // thrown along with the hull, plus a lift so it leaves the ground instead of being dragged.
        // applied after the tick: inside move() vanilla's own collision response would eat it
        double lift = Math.min(0.9, speed * 0.02);
        Vec3 launch = v.scale(cfg.kontraImpactLaunch).add(0, lift, 0);
        boolean exempt = e instanceof Player p && p.getAbilities().invulnerable;
        var time = KontraImpactBalance.ragdoll(speed, cfg.kontraRagdollMinSpeed, blastLevels);
        if (!exempt && !e.isAlive())
            PENDING.put(e, new Pending(launch, spinFor(v, speed, e), (int) Math.min(100, 20 + speed * 2), 0, true));
        else if (!exempt && time.minTicks() > 0)
            PENDING.put(e, new Pending(launch, spinFor(v, speed, e), time.minTicks(), time.maxTicks(), true));
        else PENDING.put(e, new Pending(launch, Vec3.ZERO, 0, 0, false));
        if (e instanceof Player) com.koper.koper_lib.api.core.KoperRec.log("impact",
            () -> "tick=" + now + " player=" + e.getScoreboardName() + " pos=" + e.position()
                + " speed=" + speed + " velocity=" + v + " launch=" + launch + " damage=" + damage
                + " ragdoll=" + PENDING.get(e).ragdoll());
    }

    static int blastProtection(LivingEntity entity) {
        var enchantment = entity.registryAccess().lookupOrThrow(Registries.ENCHANTMENT)
                .get(Enchantments.BLAST_PROTECTION).orElse(null);
        if (enchantment == null) return 0;
        int levels = 0;
        for (EquipmentSlot slot : new EquipmentSlot[] {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET})
            levels += Math.clamp(EnchantmentHelper.getItemEnchantmentLevel(enchantment, entity.getItemBySlot(slot)), 0, 4);
        return levels;
    }

    private record Pending(Vec3 launch, Vec3 spin, int ticks, int maxTicks, boolean ragdoll) {}
    private static final Map<LivingEntity, Pending> PENDING = new ConcurrentHashMap<>();

    public static void flush(net.minecraft.server.MinecraftServer server) {
        for (var it = PENDING.entrySet().iterator(); it.hasNext(); ) {
            var en = it.next();
            it.remove();
            LivingEntity e = en.getKey();
            Pending p = en.getValue();
            if (e.isRemoved()) continue;
            if (!p.ragdoll() || !KontraRagdoll.start(e, p.ticks(), p.launch(), p.spin(), p.maxTicks())) {
                e.setDeltaMovement(p.launch());
                e.syncVelocity = true;
                e.needsSync = true;
            }
        }
    }

    // tumble about the axis that is horizontal and across the hit, faster the harder the hit
    private static Vec3 spinFor(Vec3 v, double speed, LivingEntity e) {
        Vec3 flat = new Vec3(v.x, 0, v.z);
        Vec3 axis = flat.lengthSqr() > 1.0e-6 ? new Vec3(0, 1, 0).cross(flat).normalize()
            : new Vec3(Math.cos(e.getYRot()), 0, Math.sin(e.getYRot()));
        double rate = Math.min(0.9, 0.12 + speed * 0.015);
        var rnd = e.getRandom();
        return axis.scale(rate).add((rnd.nextDouble() - 0.5) * rate * 0.6,
            (rnd.nextDouble() - 0.5) * rate * 0.6, (rnd.nextDouble() - 0.5) * rate * 0.6);
    }

    // body ids and game time start over with the next world: a stale pose reads as a jump across the map
    static void clear() { LAST_HIT.clear(); PENDING.clear(); LAST_POSE.clear(); }

    public static void forget(UUID id) { LAST_HIT.remove(id); }

    private static final Map<Long, float[]> LAST_POSE = new ConcurrentHashMap<>();

    /**
     * Server sweep of every moving hull against the living entities around it. The entity's
     * centre is taken into the hull frame at the last and at this tick's pose, and the segment
     * between is walked in short steps, testing the entity's box against hull blocks at each pose.
     * A walk that starts outside and gets inside is a hit, even when the hull went right through
     * the entity within one tick, which the per-move collision solve can miss.
     */
    public static void sweep(net.minecraft.server.MinecraftServer server) {
        KhysicsConfig cfg = KhysicsConfig.get();
        Map<Long, float[]> seen = new java.util.HashMap<>();
        for (var en : KoperPhys.all().entrySet()) {
            long id = en.getKey();
            KontraEntry d = en.getValue();
            float[] pos = KoperPhys.getCachedPos(id), rot = KoperPhys.getCachedRot(id);
            if (pos == null || rot == null) continue;
            float[] now = {pos[0], pos[1], pos[2], rot[0], rot[1], rot[2], rot[3]};
            seen.put(id, now);
            float[] was = LAST_POSE.get(id);
            if (!cfg.kontraImpacts || was == null || d.aligned) continue;
            ServerLevel level = KoperPhys.findLevel(server, d.levelKey());
            if (level == null) continue;
            org.joml.Quaternionf qNow = new org.joml.Quaternionf(now[3], now[4], now[5], now[6]);
            org.joml.Quaternionf qWas = new org.joml.Quaternionf(was[3], was[4], was[5], was[6]);
            double move = Math.sqrt(sq(now[0] - was[0]) + sq(now[1] - was[1]) + sq(now[2] - was[2]))
                + 2.0 * Math.abs(Math.acos(Math.min(1.0, Math.abs(qNow.dot(qWas))))) * d.cachedRadius;
            if (move * 20.0 < cfg.kontraImpactMinSpeed) continue;
            double reach = d.cachedRadius + move + 2.0;
            AABB around = new AABB(pos[0] - reach, pos[1] - reach, pos[2] - reach, pos[0] + reach, pos[1] + reach, pos[2] + reach);
            for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, around, e -> e.isAlive() && !e.isSpectator() && !e.isPassenger())) {
                if (enters(d, e, id, was, qWas, now, qNow)) hit(e, id);
            }
        }
        LAST_POSE.clear();
        LAST_POSE.putAll(seen);
    }

    // the hull's motion over the tick is replayed as a screw: position lerped, rotation turned by
    // the body's angular velocity. a straight line between the two hull-frame positions is a chord
    // of the arc a spinning part sweeps, and it cut through the hull: a rotor hit people standing
    // a few blocks away without ever touching them
    private static boolean enters(KontraEntry d, LivingEntity e, long id, float[] was, org.joml.Quaternionf qWas,
                                  float[] now, org.joml.Quaternionf qNow) {
        org.joml.Vector3f axis = null;
        float turn = 0f;
        float[] raw = com.koper.koper_lib.panama.KoperPhysBridge.bodyState(d.worldHandle(), id);
        if (raw != null) {
            var w = new com.koper.koper_lib.physics.body.KhysBodyState(id, raw).omega();
            double rate = w.length();
            if (rate > 1.0e-4) { axis = new org.joml.Vector3f((float) (w.x / rate), (float) (w.y / rate), (float) (w.z / rate)); turn = (float) (rate / 20.0); }
        }
        return sweptEntry(e.position().add(0, e.getBbHeight() * 0.5, 0), e.getBbWidth() * 0.5, e.getBbHeight() * 0.5,
            was, qWas, now, qNow, axis, turn, path -> {
                java.util.List<AABB> boxes = new java.util.ArrayList<>();
                d.forEachBlockIn(path.minX, path.minY, path.minZ, path.maxX, path.maxY, path.maxZ, (local, o) -> {
                    if (!path.contains(o[0], o[1], o[2])) return;
                    for (AABB s : d.shapeAt(local)) boxes.add(s.move(o[0] - 0.5, o[1] - 0.5, o[2] - 0.5));
                });
                return boxes;
            });
    }

    /**
     * Whether a point with half size (hx, hy, hx) at world {@code c} gets into the hull during one
     * tick. The hull's motion is replayed as a screw: position lerped from {@code was} to {@code now},
     * rotation turned by {@code turn} radians about the world {@code axis} (or slerped when the axis
     * is unknown). A straight line between the two hull-frame positions is a chord of the arc a
     * spinning part sweeps; it cut through the hull and hit people well outside a rotor's reach.
     * {@code boxesNear} returns the hull's boxes, in its own frame, around a hull-frame region.
     */
    static boolean sweptEntry(Vec3 c, double hx, double hy, float[] was, org.joml.Quaternionf qWas,
                              float[] now, org.joml.Quaternionf qNow, org.joml.Vector3f axis, float turn,
                              java.util.function.Function<AABB, java.util.List<AABB>> boxesNear) {
        double reach = Math.sqrt(sq(c.x - now[0]) + sq(c.y - now[1]) + sq(c.z - now[2]));
        double travel = Math.sqrt(sq(now[0] - was[0]) + sq(now[1] - was[1]) + sq(now[2] - was[2]))
            + (axis != null ? turn * reach : 2.0 * Math.acos(Math.min(1.0, Math.abs(qNow.dot(qWas)))) * reach);
        int steps = Math.min(400, Math.max(1, (int) Math.ceil(travel / 0.2)));
        SweepPose[] poses = new SweepPose[steps + 1];
        AABB path = null;
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            org.joml.Quaternionf q = axis != null
                ? new org.joml.Quaternionf().rotationAxis(turn * t, axis).mul(qWas)
                : new org.joml.Quaternionf(qWas).slerp(qNow, t);
            float[] pos = {was[0] + (now[0] - was[0]) * t, was[1] + (now[1] - was[1]) * t, was[2] + (now[2] - was[2]) * t};
            org.joml.Vector3f l = q.transformInverse(new org.joml.Vector3f(
                (float) (c.x - pos[0]), (float) (c.y - pos[1]), (float) (c.z - pos[2])));
            poses[i] = new SweepPose(pos, new float[]{q.x, q.y, q.z, q.w}, l);
            AABB p = new AABB(l.x, l.y, l.z, l.x, l.y, l.z);
            path = path == null ? p : path.minmax(p);
        }
        double radius = Math.sqrt(2 * hx * hx + hy * hy);
        var boxes = boxesNear.apply(path.inflate(radius + 1.0));
        if (boxes.isEmpty()) return false;
        AABB entityBox = AABB.ofSize(c, 2 * hx, 2 * hy, 2 * hx);
        boolean outside = false;
        for (SweepPose pose : poses) {
            boolean inside = false;
            for (AABB box : boxes) {
                var l = pose.localCenter();
                if (l.x < box.minX - radius || l.x > box.maxX + radius || l.y < box.minY - radius
                    || l.y > box.maxY + radius || l.z < box.minZ - radius || l.z > box.maxZ + radius) continue;
                if (new KontraEntityQuery(box, pose.position(), pose.rotation()).intersects(entityBox)) {
                    inside = true;
                    break;
                }
            }
            if (!inside) outside = true;
            else if (outside) return true;
        }
        return false;
    }

    private record SweepPose(float[] position, float[] rotation, org.joml.Vector3f localCenter) {}

    private static double sq(double v) { return v * v; }
}
