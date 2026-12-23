package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperPerWorld;
import com.koper.koper_lib.config.KoperLibConfig;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

import com.koper.koper_lib.physics.carry.KhysCarryZone;

import java.util.function.LongFunction;
import java.util.function.Predicate;

// the whole "riding a kontra" thing in ONE place. every entity carries a little Mind:
// which deck it stands on + the last platform pose it already moved with + leftover momentum.
// inherited motion goes INTO Entity.move's own delta (see KontraCollideRedirectMixin), so
// vanilla's input-vs-output flag compare stays honest — friction, jumps, fall dmg all native.
// no more carry passes chasing the player from outside. hello people reading this o/
public final class KontraGlue {

    private KontraGlue() {}

    public static final class Mind {
        public long deckId;              // kontra we ride, 0 = nothing
        public int lostTicks;            // ticks since last real deck support
        public float[] basePos, baseRot; // platform pose we already moved with
        public double ghostX, ghostY, ghostZ; // platform momentum, m/tick, decays when off deck
        public double fedX, fedY, fedZ;  // inherited we injected THIS tick
        public boolean fedCarry;         // true = exact platform carry, false = ghost momentum
        public boolean fedSpent;         // the solve consumed it already (one move per feed)
        public int fedTick = Integer.MIN_VALUE;
        public int stampTick = Integer.MIN_VALUE;
        public long lastRideNanos;       // visuals grace
        public float[] deckRot;          // support frame from the solve, HUD/camera stuff
        public boolean leftDeck;         // released, the ground/wall flags still describe the deck
        public long parkedId;            // parked body last stood on: vanilla ground, but still the support
        public float[] parkedPos, parkedRot; // its pose while parked, the base the carry resumes from
    }

    public interface MindHaver { Mind koper$rideMind(); }

    // flat pose peek: [px,py,pz, qx,qy,qz,qw, radius, aligned(1/0)] or null when gone.
    // client side fills this from KenderClientState (packet pose!), server reads KoperPhys.
    public static volatile LongFunction<float[]> CLIENT_POSE = null;
    // "is this THE local player" — inherited on the client is local-player-only,
    // everything else is server-synced anyway
    public static volatile Predicate<Entity> CLIENT_LOCAL = null;
    public static volatile Predicate<Entity> CLIENT_FAST = e -> false;
    public static volatile java.util.function.BiFunction<Entity,Vec3,Vec3> CLIENT_DEPARTURE = (e,at) -> null;
    // the ride is an exact move with the body: terrain never sweeps it, a fast body would only find walls
    // with it. the body's own collision handles terrain. the client player rides like this only inside a
    // body-relative motion session, before that the old world-space glue runs
    public static boolean fastCarry(Entity e) {
        return !e.level().isClientSide() || CLIENT_FAST.test(e);
    }
    // client: a body carries this (non-local) entity and places it every frame, see KontraRideClient.framed
    public static volatile Predicate<Entity> CLIENT_FRAMED = e -> false;
    // client: vanilla's position for a carried entity, kept for the moment the body lets it go
    public static volatile java.util.function.BiConsumer<Entity, Vec3> CLIENT_VANILLA_TARGET = (e, at) -> {};
    // client: the body block at a world cell under this tick's pose (water on bodies for entity fluid checks)
    public static volatile java.util.function.Function<net.minecraft.core.BlockPos, net.minecraft.world.level.block.state.BlockState> CLIENT_BODY_BLOCK = pos -> null;
    // carry zone of a body as the client sees it, see KhysCarryZone
    public static volatile LongFunction<KhysCarryZone> CLIENT_ZONE = id -> null;
    public static volatile Predicate<Entity> CLIENT_VACUUM = e -> false;

    // a live body whose zone cannot be built rides on the old reach test, once reported per body
    private static final java.util.Set<Long> ZONELESS = KoperPerWorld.all(java.util.concurrent.ConcurrentHashMap.newKeySet());
    // 16 blocks/tick = 320 m/s. Koper gliders move fast; the old 8 was only a teleport guard
    // sized for walking-speed ships
    private static final double MAX_INHERITED_SQ = 256.0;

    public static Mind mind(Entity e) {
        return ((MindHaver) e).koper$rideMind();
    }

    public static boolean tracked(Entity e) {
        return e != null && mind(e).deckId != 0L;
    }

    // called from the move() head, once per tick per entity. returns delta + inherited.
    public static Vec3 feedInherited(Entity self, MoverType type, Vec3 delta) {
        boolean client = self.level().isClientSide();
        if (client) {
            Predicate<Entity> local = CLIENT_LOCAL;
            if (local == null || !local.test(self)) return delta;
        } else {
            // server players re-sim their CLIENT-claimed delta — inherited is already baked in
            if (type != MoverType.SELF || self instanceof Player) return delta;
        }
        Mind m = mind(self);
        if (self.tickCount == m.stampTick) return delta; // second move() this tick, already fed
        m.stampTick = self.tickCount;
        m.fedX = m.fedY = m.fedZ = 0.0;
        m.fedCarry = false;
        m.fedSpent = false;
        m.fedTick = self.tickCount;

        if (self.isSpectator()) {
            m.deckId = 0L;
            zeroGhost(m);
            return delta;
        }
        resumeFromParked(self, m);
        if (m.deckId != 0L) {
            float[] pose = peekPose(self, m.deckId);
            if (pose == null) {
                release(self, m, "deck-gone", true);
                return ghostFeed(self, m, delta);
            }
            if (pose[8] > 0.5f) { // parked on grid = plain solid blocks now, nothing to inherit
                release(self, m, "parked", false);
                return delta;
            }
            if (m.basePos == null || m.baseRot == null) {
                m.basePos = new float[]{pose[0], pose[1], pose[2]};
                m.baseRot = new float[]{pose[3], pose[4], pose[5], pose[6]};
                return delta;
            }
            double px = self.getX(), py = self.getY(), pz = self.getZ();
            double[] local = invRot(px - m.basePos[0], py - m.basePos[1], pz - m.basePos[2], m.baseRot);
            double[] now = fwdRot(local[0], local[1], local[2], new float[]{pose[3], pose[4], pose[5], pose[6]});
            double ix = pose[0] + now[0] - px;
            double iy = pose[1] + now[1] - py;
            double iz = pose[2] + now[2] - pz;
            float[] oldRot = m.baseRot.clone();
            m.basePos[0] = pose[0]; m.basePos[1] = pose[1]; m.basePos[2] = pose[2];
            m.baseRot[0] = pose[3]; m.baseRot[1] = pose[4]; m.baseRot[2] = pose[5]; m.baseRot[3] = pose[6];
            double sq = ix * ix + iy * iy + iz * iz;
            if (!Double.isFinite(sq) || (sq > MAX_INHERITED_SQ && !fastCarry(self))) {
                release(self, m, "carry-far", false);
                zeroGhost(m);
                return delta;
            }
            if (!client && !(self instanceof Player)) turnWithBody(self, oldRot, pose);
            m.ghostX = ix; m.ghostY = iy; m.ghostZ = iz; // stepping off keeps this as momentum
            m.fedX = ix; m.fedY = iy; m.fedZ = iz;
            m.fedCarry = true;
            return sq < 1.0e-10 ? delta : delta.add(ix, iy, iz);
        }
        return ghostFeed(self, m, delta);
    }

    // off-deck leftover momentum, bleeds out instead of vanishing — jump off a moving ship
    // and you fly WITH it, not like it never existed
    private static Vec3 ghostFeed(Entity self, Mind m, Vec3 delta) {
        double sq = m.ghostX * m.ghostX + m.ghostY * m.ghostY + m.ghostZ * m.ghostZ;
        if (sq < 1.0e-8) {
            zeroGhost(m);
            return delta;
        }
        double gx = m.ghostX, gy = m.ghostY, gz = m.ghostZ;
        dragGhost(self, m);
        m.fedX = gx; m.fedY = gy; m.fedZ = gz;
        return delta.add(gx, gy, gz);
    }

    private static void dragGhost(Entity self, Mind m) {
        // the first free move after the deck vanished still carries its ground and wall flags; read as a
        // landing they ate 30% of the momentum of everything standing on a destroyed moving deck
        boolean stale = m.leftDeck;
        m.leftDeck = false;
        if (!stale && (self.onGround() || self.verticalCollision)) {
            // vertical momentum DIES on landing — keeping it relaunched the player every
            // touchdown, bouncing them across the map like a rubber ball (koper report)
            m.ghostX *= 0.7; m.ghostZ *= 0.7; m.ghostY = 0.0;
        }
        if (!stale && self.horizontalCollision) {
            m.ghostX *= 0.8; m.ghostY *= 0.6; m.ghostZ *= 0.8;
        }
        if (self.isInWater()) {
            m.ghostX *= 0.9; m.ghostY *= 0.9; m.ghostZ *= 0.9;
        }
        boolean vacuum = self.level().isClientSide() ? CLIENT_VACUUM.test(self)
            : com.koper.koper_lib.physics.dim.KhysDimensions.getFor(self.level().dimension().identifier().toString()).flight().vacuumMomentum();
        if (!vacuum) { m.ghostX *= 0.99; m.ghostY *= 0.99; m.ghostZ *= 0.99; }
        if (Math.abs(m.ghostY) < 0.01) m.ghostY = 0.0;
    }

    private static void zeroGhost(Mind m) {
        m.ghostX = m.ghostY = m.ghostZ = 0.0;
    }

    // tracking transitions, right after the solve + vanilla collide ran
    public static void afterMove(Entity self, KontraRide.Ride r, Vec3 solved, Vec3 afterVanilla) {
        Vec3 at=afterVanilla!=null?self.position().add(afterVanilla):self.position();
        Mind m = mind(self);
        boolean grounded = r != null && r.onGround && r.kontraId != 0L;
        if (grounded) {
            if (m.deckId != r.kontraId) {
                dbg(self, "ride ON id=" + r.kontraId + " (was " + m.deckId + ")");
                m.deckId = r.kontraId;
                m.basePos = null;
                m.baseRot = null;
                float[] pose = peekPose(self, m.deckId);
                if (pose != null && pose[8] < 0.5f) {
                    m.basePos = new float[]{pose[0], pose[1], pose[2]};
                    m.baseRot = new float[]{pose[3], pose[4], pose[5], pose[6]};
                }
            }
            m.deckRot = r.obbRot != null ? r.obbRot.clone() : m.deckRot;
            KontraStanders.track(self);
            m.lostTicks = 0;
            m.lastRideNanos = System.nanoTime();
            com.koper.koper_lib.network.KontraMotionServer.track(self);
            return;
        }
        boolean worldFloor = solved != null && afterVanilla != null
            && solved.y < -1.0e-7 && afterVanilla.y - solved.y > 1.0e-7;
        if (worldFloor) noteParkedFloor(self, m, at);
        if (m.deckId == 0L) return;
        // in a body-relative session the server ends the ride: it gets this position in the body's frame
        // and answers with a leave. releasing here first would stop the reports it needs to see that
        if (self.level().isClientSide() && CLIENT_FAST.test(self)) { m.lostTicks++; return; }

        // vanilla floor caught a fall the solve let through = we stand on the WORLD now
        if (worldFloor) {
            releaseAt(self, m, "world-ground", true, at);
            return;
        }
        float[] pose = peekPose(self, m.deckId);
        if (pose == null) {
            releaseAt(self, m, "deck-gone", true, at);
            return;
        }
        // not touching anything: the ride holds as long as the entity stays in the body's space. a jump,
        // a fall inside a tall cabin or creative flight off the deck keep riding; there is no timer
        if (!inZone(self, m.deckId, at, pose)) {
            // a plane is many bodies joined together: leaving the wing's zone over the hull is not leaving the
            // plane. hand the rider to the joined body whose zone it is in, release only when it is in none
            long next = joinedZoneAt(self, m.deckId, at);
            if (next == 0L) {
                releaseAt(self, m, "left-zone", true, at);
                return;
            }
            com.koper.koper_lib.physics.carry.KhysCarryTrace.event(false, "handover", self.getId(), 0,
                self.getType().toShortString() + " body " + m.deckId + " -> " + next);
            m.deckId = next;
            float[] np = peekPose(self, next);
            m.basePos = new float[]{np[0], np[1], np[2]};
            m.baseRot = new float[]{np[3], np[4], np[5], np[6]};
        }
        m.lostTicks++;
        KontraStanders.track(self);
    }

    /** Whether {@code at} (the entity's feet) is inside the carry zone of {@code body}, as this side sees it. */
    public static boolean inCarryZone(Entity self, long body, Vec3 at) {
        float[] pose = peekPose(self, body);
        return pose != null && inZone(self, body, at, pose);
    }

    // middle of the entity's box, in the body's frame, against the body's carry zone
    static boolean inZone(Entity self, long deckId, Vec3 at, float[] pose) {
        KhysCarryZone zone = zone(self, deckId);
        double cx = at.x, cy = at.y + self.getBbHeight() * 0.5, cz = at.z;
        if (zone == null) {
            if (ZONELESS.add(deckId))
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[Khysics] carry zone of body {} is missing on the {}; "
                    + "riders on it fall back to a reach test around the body centre", deckId, self.level().isClientSide() ? "client" : "server");
            double dx = cx - pose[0], dy = cy - pose[1], dz = cz - pose[2];
            double reach = pose[7] + 2.0;
            return dx * dx + dy * dy + dz * dz <= reach * reach;
        }
        double[] l = invRot(cx - pose[0], cy - pose[1], cz - pose[2], new float[]{pose[3], pose[4], pose[5], pose[6]});
        return zone.contains(l[0], l[1], l[2]);
    }

    // server only: the joined body (same assembly) whose carry zone holds the entity, 0 when none does
    private static long joinedZoneAt(Entity self, long deckId, Vec3 at) {
        if (self.level().isClientSide()) return 0L;
        for (long other : KoperPhys.assemblyOf(deckId)) {
            if (other == deckId) continue;
            float[] p = peekPose(self, other);
            if (p != null && p[8] < 0.5f && inZone(self, other, at, p)) return other;
        }
        return 0L;
    }

    private static KhysCarryZone zone(Entity self, long id) {
        if (self.level().isClientSide()) return CLIENT_ZONE.apply(id);
        KontraEntry d = KoperPhys.all().get(id);
        return d == null ? null : KhysCarryZone.of(d.offsets());
    }

    // a mob on a turning deck turns with it, or it spins in place relative to the deck it stands on
    private static void turnWithBody(Entity self, float[] before, float[] pose) {
        double[] f0 = fwdRot(0, 0, 1, before), f1 = fwdRot(0, 0, 1, new float[]{pose[3], pose[4], pose[5], pose[6]});
        if (f0[0] * f0[0] + f0[2] * f0[2] < 1.0e-6 || f1[0] * f1[0] + f1[2] * f1[2] < 1.0e-6) return;
        float turn = (float) Math.toDegrees(Math.atan2(-f1[0], f1[2]) - Math.atan2(-f0[0], f0[2]));
        turn = net.minecraft.util.Mth.wrapDegrees(turn);
        if (Math.abs(turn) < 1.0e-4f) return;
        self.setYRot(self.getYRot() + turn);
        self.setYHeadRot(self.getYHeadRot() + turn);
        if (self instanceof net.minecraft.world.entity.LivingEntity le) le.yBodyRot += turn;
    }

    // ── parked bodies ───────────────────────────────────────────────────────────────
    // a body resting on the world grid is plain solid blocks to vanilla, so an entity on it stands on
    // "the world" and the ride ends. the body is still what holds it up. when it moves off again the ride
    // has to be there on the first tick: a lift leaving its stop rose into a player nobody was carrying,
    // the player sank into the plate and went through it (KL-134)

    private static void noteParkedFloor(Entity self, Mind m, Vec3 at) {
        // on the client only the local player carries itself, everything else is placed by the server
        if (self.level().isClientSide()) {
            Predicate<Entity> local = CLIENT_LOCAL;
            if (local == null || !local.test(self)) return;
        }
        var box = self.getBoundingBox();
        double half = (box.maxX - box.minX) * 0.5;
        int y = (int) Math.floor(at.y - 0.05);
        long found = 0L;
        var cell = new net.minecraft.core.BlockPos.MutableBlockPos();
        scan:
        for (int x = (int) Math.floor(at.x - half); x <= (int) Math.floor(at.x + half); x++)
            for (int z = (int) Math.floor(at.z - half); z <= (int) Math.floor(at.z + half); z++) {
                found = KontraSolidBook.ownerAt(self.level(), cell.set(x, y, z));
                if (found != 0L) break scan;
            }
        float[] pose = found == 0L ? null : peekPose(self, found);
        if (pose == null) { m.parkedId = 0L; m.parkedPos = null; m.parkedRot = null; return; }
        m.parkedId = found;
        m.parkedPos = new float[]{pose[0], pose[1], pose[2]};
        m.parkedRot = new float[]{pose[3], pose[4], pose[5], pose[6]};
    }

    /** The parked body under this entity started moving: it rides again, from the pose the body rested at. */
    public static boolean resumeFromParked(Entity self, Mind m) {
        if (m.parkedId == 0L || m.deckId != 0L) return false;
        float[] pose = peekPose(self, m.parkedId);
        if (pose == null) { m.parkedId = 0L; m.parkedPos = null; m.parkedRot = null; return false; }
        if (pose[8] > 0.5f) return false;
        long id = m.parkedId;
        float[] basePos = m.parkedPos, baseRot = m.parkedRot;
        m.parkedId = 0L; m.parkedPos = null; m.parkedRot = null;
        // jumped or flew away from it while it stood: the last support was not this body any more
        if (!inZone(self, id, self.position(), pose)) return false;
        m.deckId = id;
        m.basePos = basePos;
        m.baseRot = baseRot;
        m.lostTicks = 0;
        m.lastRideNanos = System.nanoTime();
        com.koper.koper_lib.physics.carry.KhysCarryTrace.event(self.level().isClientSide(), "resume-parked", self.getId(), 0,
            self.getType().toShortString() + " body " + id);
        if (!self.level().isClientSide()) com.koper.koper_lib.network.KontraMotionServer.track(self);
        return true;
    }

    public static void release(Entity self, Mind m, String why, boolean keepGhost) {
        releaseAt(self,m,why,keepGhost,self.position());
    }
    private static void releaseAt(Entity self, Mind m, String why, boolean keepGhost,Vec3 at) {
        if (m.deckId != 0L) {
            dbg(self, "ride OFF id=" + m.deckId + " why=" + why);
            com.koper.koper_lib.physics.carry.KhysCarryTrace.event(self.level().isClientSide(), "release", self.getId(), 0,
                self.getType().toShortString() + " body " + m.deckId + " why " + why);
        }
        if (keepGhost && fastCarry(self)) {
            Vec3 velocity=self.level().isClientSide()?CLIENT_DEPARTURE.apply(self,at):com.koper.koper_lib.network.KontraMotionServer.pointVelocity(m.deckId,at);
            if (velocity!=null && KontraFrame.finite(velocity)) { m.ghostX=velocity.x; m.ghostY=velocity.y; m.ghostZ=velocity.z; }
        }
        // only a deck that vanished under the entity: a mob shoved off the bumper or walking off keeps
        // the old landing drag, or it rode on in front of the hull at full speed and ended under the wheels
        m.leftDeck = keepGhost && m.deckId != 0L && ("kontra-destroyed".equals(why) || "deck-gone".equals(why));
        if (m.deckId != 0L) KontraStanders.released(self);
        m.deckId = 0L;
        m.basePos = null;
        m.baseRot = null;
        m.lostTicks = 0;
        m.deckRot = null;
        if (!keepGhost) zeroGhost(m);
    }

    // consume-once: the solve treats the platform carry as an exact rigid transform and must
    // NOT sweep it. only the move that fed it may take it — later same-tick probes get zero.
    // ghost momentum is not a rigid carry (it should collide), so it never comes out of here.
    public static Vec3 takeFedCarry(Entity self) {
        Mind m = mind(self);
        if (!m.fedCarry || m.fedSpent || m.fedTick != self.tickCount) return Vec3.ZERO;
        m.fedSpent = true;
        return new Vec3(m.fedX, m.fedY, m.fedZ);
    }

    private static float[] peekPose(Entity self, long id) {
        if (self.level().isClientSide()) {
            LongFunction<float[]> peek = CLIENT_POSE;
            return peek != null ? peek.apply(id) : null;
        }
        float[] p = KoperPhys.getCachedPos(id);
        float[] r = KoperPhys.getCachedRot(id);
        KontraEntry d = KoperPhys.all().get(id);
        if (p == null || r == null || d == null) return null;
        return new float[]{p[0], p[1], p[2], r[0], r[1], r[2], r[3], d.cachedRadius, d.aligned ? 1f : 0f};
    }

    // movement budget while tracked — fed carry vs own input vs what survived the solve and
    // vanilla, plus dm/shift/hand so a pilot-lock freeze is visible too. "frozen on a flying
    // kontra" class bugs are unfixable without these numbers
    public static void budgetDbg(Entity self, Vec3 delta, Vec3 solved, Vec3 after) {
        if (!KoperLibConfig.get().debugMode) return;
        Mind m = mind(self);
        if (m.deckId == 0L || self.tickCount % 10 != 0) return;
        double ownX = delta.x - m.fedX, ownY = delta.y - m.fedY, ownZ = delta.z - m.fedZ;
        Vec3 dm = self.getDeltaMovement();
        String hand = self instanceof Player p ? p.getMainHandItem().getItem().toString() : "-";
        com.koper.koper_lib.coremod.KoperCore.LOGGER.info(
                "[RideDbg] ({}) {}#{} budget deck={} fed=({},{},{}) own=({},{},{}) solved=({},{},{}) after=({},{},{}) dm=({},{},{}) ground={} shift={} hand={}",
                self.level().isClientSide() ? "C" : "S", self.getType().toShortString(), self.getId(), m.deckId,
                f3(m.fedX), f3(m.fedY), f3(m.fedZ), f3(ownX), f3(ownY), f3(ownZ),
                f3(solved.x), f3(solved.y), f3(solved.z), f3(after.x), f3(after.y), f3(after.z),
                f3(dm.x), f3(dm.y), f3(dm.z),
                self.onGround(), self.isShiftKeyDown(), hand);
    }

    private static String f3(double v) {
        return String.format(java.util.Locale.ROOT, "%.3f", v);
    }

    static void dbg(Entity self, String msg) {
        if (!KoperLibConfig.get().debugMode) return;
        // who exactly — mob riding bugs are invisible without the entity name in the log
        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[RideDbg] ({}) {}#{} {}", self.level().isClientSide() ? "C" : "S",
                self.getType().toShortString(), self.getId(), msg);
    }

    private static double[] invRot(double x, double y, double z, float[] q) {
        return rot(x, y, z, -q[0], -q[1], -q[2], q[3]);
    }

    private static double[] fwdRot(double x, double y, double z, float[] q) {
        return rot(x, y, z, q[0], q[1], q[2], q[3]);
    }

    private static double[] rot(double x, double y, double z, double qx, double qy, double qz, double qw) {
        double tx = 2 * (qy * z - qz * y), ty = 2 * (qz * x - qx * z), tz = 2 * (qx * y - qy * x);
        return new double[]{x + qw * tx + qy * tz - qz * ty, y + qw * ty + qz * tx - qx * tz,
                z + qw * tz + qx * ty - qy * tx};
    }
}
