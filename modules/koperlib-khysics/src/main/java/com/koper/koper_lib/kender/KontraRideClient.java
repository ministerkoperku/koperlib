package com.koper.koper_lib.kender;

import com.koper.koper_lib.config.KoperLibConfig;
import com.koper.koper_lib.physics.KhysicsWand;
import com.koper.koper_lib.physics.KontraGlue;
import com.koper.koper_lib.physics.KontraRide;
import com.koper.koper_lib.physics.shape.KhysShapeCache;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

// client half of riding: builds the kontra collision set for the unified move solve
// (KontraGlue + KontraCollideRedirectMixin do the actual thinking) + camera/HUD fluff.
// the old carry/push/probe circus lived here — gone, one solve owns everything now.
@Environment(EnvType.CLIENT)
public final class KontraRideClient {

    private KontraRideClient() {
    }

    public enum CameraMode {
        VANILLA("vanilla", "vanilla"),
        LOCKED("locked", "locked"),
        KONTRA_ROT("kontra_rot", "kontra rotation");

        private final String id;
        private final String label;

        CameraMode(String id, String label) {
            this.id = id;
            this.label = label;
        }

        public String id() {
            return id;
        }

        public String label() {
            return label;
        }

        CameraMode next() {
            CameraMode[] all = values();
            return all[(ordinal() + 1) % all.length];
        }

        static CameraMode byId(String id) {
            if (id == null)
                return VANILLA;
            for (CameraMode mode : values()) {
                if (mode.id.equals(id) || mode.label.equals(id))
                    return mode;
            }
            return VANILLA;
        }
    }

    private static float[] smoothRideRot;
    private static long smoothRideRotId;
    private static long smoothRideRotNanos;
    private static long lastDebugHudNanos;
    private static final long VISUAL_GRACE_NANOS = 650_000_000L;
    private static final long ROT_SMOOTH_NANOS = 120_000_000L;
    static final KeyMapping.Category KOPER_KEYS = KeyMapping.Category
            .register(Identifier.fromNamespaceAndPath("koper_lib", "koperlib"));
    private static final KeyMapping CAMERA_MODE_KEY = new KeyMapping(
            "key.koper_lib.kontra_camera_mode",
            InputConstants.Type.KEYBOARD,
            InputConstants.KEY_K,
            KOPER_KEYS);
    private static final TagKey<Item> HELM = TagKey.create(Registries.ITEM,
            Identifier.fromNamespaceAndPath("koperlib", "helm"));
    private static CameraMode cameraMode = CameraMode.VANILLA;

    public static void register() {
        cameraMode = CameraMode.byId(com.koper.koper_lib.physics.KhysicsConfig.get().kontraCameraMode);
        KontraRide.CLIENT_HOOK = KontraRideClient::clamp;
        // the glue needs to know who's local and where the kontras are (PACKET pose,
        // same one the solve collides against — render lerp lies mid-tick)
        KontraGlue.CLIENT_LOCAL = ent -> ent instanceof LocalPlayer lp && lp == Minecraft.getInstance().player;
        KontraGlue.CLIENT_FAST = KontraMotionClient::fast;
        KontraGlue.CLIENT_DEPARTURE = KontraMotionClient::departure;
        KontraGlue.CLIENT_VACUUM = KontraMotionClient::vacuum;
        KontraGlue.CLIENT_ZONE = id -> {
            KenderClientState.KontraRenderData k = KenderClientState.getById(id);
            return k == null ? null : com.koper.koper_lib.physics.carry.KhysCarryZone.of(k.offsets);
        };
        KontraGlue.CLIENT_FRAMED = KontraRideClient::framed;
        KontraGlue.CLIENT_BODY_BLOCK = KenderClientState::tickBlockStateAt;
        KhysDryHullClient.init();
        com.koper.koper_lib.physics.query.KontraBoxProbe.CLIENT = KontraRideClient::bodyInBox;
        com.koper.koper_lib.physics.query.KontraBoxProbe.CLIENT_CARRIED = KontraRideClient::bodyInBoxCarried;
        com.koper.koper_lib.physics.KhysBodyFluids.CLIENT = KenderClientState::bodyFluidNear;
        com.koper.koper_lib.physics.KhysBodyFluids.CLIENT_POINT = point -> {
            for (var body : KenderBodyBuckets.withFluid()) {
                float[] pos = KenderClientState.phasePos(body), rot = KenderClientState.phaseRot(body);
                if (pos == null || rot == null) continue;
                var local = KenderClientState.localAtPoint(body, point.x, point.y, point.z, pos, rot);
                var state = local == null ? null : body.localMap.get(local);
                if (state != null && !state.getFluidState().isEmpty()) return state.getFluidState();
            }
            return net.minecraft.world.level.material.Fluids.EMPTY.defaultFluidState();
        };
        KontraGlue.CLIENT_VANILLA_TARGET = (e, at) -> VANILLA_TARGET.put(e.getId(), at);
        KontraGlue.CLIENT_POSE = id -> {
            KenderClientState.KontraRenderData k = KenderClientState.getById(id);
            if (k == null || k.currPos == null || k.currRot == null)
                return null;
            float radius = (float) Math.sqrt(k.obbHalfX * k.obbHalfX + k.obbHalfY * k.obbHalfY
                    + k.obbHalfZ * k.obbHalfZ);
            return new float[] { k.currPos[0], k.currPos[1], k.currPos[2],
                    k.currRot[0], k.currRot[1], k.currRot[2], k.currRot[3],
                    radius, k.aligned ? 1f : 0f };
        };
        // parked kontras answer vanilla collision queries as real blocks (see
        // KontraSolidBlocksMixin)
        com.koper.koper_lib.physics.KontraSolidBook.CLIENT =
            new com.koper.koper_lib.physics.KontraSolidBook.ClientLookup() {
                @Override public boolean any() { return KenderClientState.anyBodies(); }
                @Override public net.minecraft.world.level.block.state.BlockState at(net.minecraft.core.BlockPos pos) {
                    return KenderClientState.alignedSolidAt(pos);
                }
                @Override public java.util.List<net.minecraft.world.phys.AABB> shapeAt(net.minecraft.core.BlockPos pos) {
                    return KenderClientState.alignedShapeAt(pos);
                }
                @Override public long ownerAt(net.minecraft.core.BlockPos pos) {
                    return KenderClientState.alignedOwnerAt(pos);
                }
            };
        // packet poses go live at tick start, in phase with the player's own lerp
        ClientTickEvents.START_CLIENT_TICK.register(mc -> { KenderClientState.latchTick(); KontraMotionClient.applyPending(); });
        ClientTickEvents.END_CLIENT_TICK.register(mc -> KenderClientState.tickGridBlockEntities());
        ClientTickEvents.END_CLIENT_TICK.register(KontraTerrainLight::tick);
        ClientTickEvents.END_CLIENT_TICK.register(KhysRecClientProbes::tick);
        ClientTickEvents.END_CLIENT_TICK.register(ChunkViewProbe::tick);
        KhysRecHitches.register();
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            tickCameraKey(mc);
            KontraMachineCamera.tick(mc);
            tickDebugHud(mc);
        });
    }

    public static void onTransformUpdate(long id, long updateNanos) {
        // render smoothing only, riding doesn't care — the glue reads poses itself
    }

    public static void clear() {
        KontraMachineCamera.clear();
        STANDERS.clear();
        VANILLA_TARGET.clear();
        KontraMotionClient.clear();
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null)
            KontraGlue.release(mc.player, KontraGlue.mind(mc.player), "clear-all", false);
    }

    public static void onKontraRemoved(long kontraId) {
        if (kontraId == 0L)
            return;
        STANDERS.removeBody(kontraId, KontraRideClient::unframe);
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null)
            return;
        KontraGlue.Mind m = KontraGlue.mind(p);
        // keep the ghost momentum — deck exploding under you shouldn't freeze you mid-air
        if (m.deckId == kontraId)
            KontraGlue.release(p, m, "kontra-removed", true);
    }

    public static float[] visualRideRot(Entity entity) {
        Minecraft mc = Minecraft.getInstance();
        if (!(entity instanceof LocalPlayer player) || player != mc.player || player.getAbilities().flying)
            return null;
        long nowNs = System.nanoTime();
        KenderClientState.KontraRenderData k = visualKontraFor(player, nowNs);
        if (k == null)
            return null;
        float[] frameRot = KenderClientState.renderRot(k, nowNs);
        return frameRot != null ? smoothRideRot(k.id, frameRot, nowNs) : null;
    }

    public static float[] collisionRideRot(Entity entity) {
        Minecraft mc = Minecraft.getInstance();
        if (!(entity instanceof LocalPlayer player) || player != mc.player || player.getAbilities().flying)
            return null;
        KontraGlue.Mind m = KontraGlue.mind(player);
        if (m.deckId == 0L)
            return null;
        long nowNs = System.nanoTime();
        if (!isRideLocked(player) && nowNs - m.lastRideNanos > VISUAL_GRACE_NANOS)
            return null;
        return new float[] { 0f, 0f, 0f, 1f };
    }

    public static Vec3 renderRideOffset(Entity entity) {
        return Vec3.ZERO;
    }

    // walking on a deck: nothing, the model is drawn where the hitbox is (the old visual glue made the
    // two drift apart). sitting on a seat: the seat follows the ship's PACKET pose once a tick and
    // vanilla lerps the rider on its own clock, while kender draws the ship on another one. at 12
    // blocks/s that put the camera up to a block off the seat and made it jump when a packet came in
    // out of step (koper: "the player flies off the chair for under a second"). so the rider is
    // drawn where kender draws the seat THIS frame
    public static Vec3 renderRideOffset(Entity entity, float tickDelta) {
        if (entity instanceof LocalPlayer player && KontraMotionClient.managed(player)) {
            var k = KenderClientState.getById(KontraGlue.mind(player).deckId);
            if (k != null && k.prevPos != null && k.prevRot != null) {
                float[] p = KenderClientState.renderPos(k, System.nanoTime());
                float[] q = KenderClientState.renderRot(k, System.nanoTime());
                if (p != null && q != null) {
                    var previous = new com.koper.koper_lib.physics.KontraFrame(new Vec3(k.prevPos[0],k.prevPos[1],k.prevPos[2]),
                        new org.joml.Quaterniond(k.prevRot[0],k.prevRot[1],k.prevRot[2],k.prevRot[3]),Vec3.ZERO,Vec3.ZERO,Vec3.ZERO,0);
                    var current = new com.koper.koper_lib.physics.KontraFrame(new Vec3(k.currPos[0],k.currPos[1],k.currPos[2]),
                        new org.joml.Quaterniond(k.currRot[0],k.currRot[1],k.currRot[2],k.currRot[3]),Vec3.ZERO,Vec3.ZERO,Vec3.ZERO,0);
                    Vec3 local = previous.toLocal(new Vec3(entity.xo,entity.yo,entity.zo)).lerp(current.toLocal(entity.position()),tickDelta);
                    var rendered = new com.koper.koper_lib.physics.KontraFrame(new Vec3(p[0],p[1],p[2]),
                        new org.joml.Quaterniond(q[0],q[1],q[2],q[3]),Vec3.ZERO,Vec3.ZERO,Vec3.ZERO,0);
                    Vec3 vanilla = new Vec3(net.minecraft.util.Mth.lerp(tickDelta,entity.xo,entity.getX()),
                        net.minecraft.util.Mth.lerp(tickDelta,entity.yo,entity.getY()),net.minecraft.util.Mth.lerp(tickDelta,entity.zo,entity.getZ()));
                    return rendered.toWorld(local).subtract(vanilla);
                }
            }
        }
        if (!(entity.getVehicle() instanceof com.koper.koper_lib.physics.KontraSeat seat)) return Vec3.ZERO;
        KenderClientState.KontraRenderData k = KenderClientState.getById(seat.kontraId());
        if (k == null) return Vec3.ZERO;
        long nowNs = System.nanoTime();
        float[] p = KenderClientState.renderPos(k, nowNs);
        float[] r = KenderClientState.renderRot(k, nowNs);
        if (p == null || r == null) return Vec3.ZERO;
        float[] l = seat.localPos();
        org.joml.Vector3f w = new org.joml.Quaternionf(r[0], r[1], r[2], r[3]).transform(new org.joml.Vector3f(l[0], l[1], l[2]));
        // where the rider belongs: kender's seat this frame plus the seat's fixed riding point. the rider's
        // own x-minus-seat's x was tried first and is one tick off whenever the seat moved and the rider
        // was not yet put back on it, which pushed the camera a tick's travel off the seat (omni's ride csv)
        // minus the rider's own attachment point, as vanilla's positionRider does: without it every rider
        // on a body was drawn 0.6 above where the server seats them (owner: floating above the chair)
        Vec3 attach = seat.getPassengerRidingPosition(entity).subtract(seat.position())
            .subtract(entity.getVehicleAttachmentPoint(seat));
        double riderX = net.minecraft.util.Mth.lerp(tickDelta, entity.xo, entity.getX());
        double riderY = net.minecraft.util.Mth.lerp(tickDelta, entity.yo, entity.getY());
        double riderZ = net.minecraft.util.Mth.lerp(tickDelta, entity.zo, entity.getZ());
        Vec3 off = new Vec3(p[0] + w.x + attach.x - riderX, p[1] + w.y + attach.y - riderY, p[2] + w.z + attach.z - riderZ);
        // a pose from another world or a teleport is not a lag to hide
        return com.koper.koper_lib.physics.KontraFrame.finite(off) ? off : Vec3.ZERO;
    }

    private static final KenderStanders STANDERS = new KenderStanders();
    // where vanilla's packets want an entity while a body carries it, for the moment the body lets go
    // is a body block inside this world box, at the pose of the tick the player moves in
    private static boolean bodyInBox(net.minecraft.world.phys.AABB box) {
        return bodyInBoxCarried(box, 0L);
    }

    // the body carrying the asker at its pose of this tick, the others as every entity read sees them
    private static boolean bodyInBoxCarried(net.minecraft.world.phys.AABB box, Long carrier) {
        for (KenderClientState.KontraRenderData k : KenderClientState.all()) {
            boolean carries = carrier != null && carrier != 0L && k.id == carrier;
            float[] pos = carries && k.currPos != null ? k.currPos : KenderClientState.phasePos(k);
            float[] rot = carries && k.currRot != null ? k.currRot : KenderClientState.phaseRot(k);
            if (pos == null || rot == null || k.states.length == 0) continue;
            double far = Math.sqrt(k.obbHalfX * k.obbHalfX + k.obbHalfY * k.obbHalfY + k.obbHalfZ * k.obbHalfZ) + 3.0;
            if (box.getCenter().distanceToSqr(pos[0], pos[1], pos[2]) > far * far) continue;
            if (com.koper.koper_lib.physics.query.KontraBoxProbe.overlaps(box, pos, rot,
                    k.offsets[0] - k.locals[0], k.offsets[1] - k.locals[1], k.offsets[2] - k.locals[2], cell -> {
                        Integer index = k.indicesByLocal.get(cell);
                        return index == null || k.states[index] == null ? null
                            : KhysShapeCache.get(k.states[index], k.localData.get(cell));
                    })) return true;
        }
        return false;
    }

    private static final java.util.Map<Integer, Vec3> VANILLA_TARGET = new java.util.HashMap<>();

    public static void standers(com.koper.koper_lib.network.KontraStandersPayload payload) {
        STANDERS.accept(payload, System.nanoTime(), KontraRideClient::unframe);
    }

    // anything else a body carries: a mob, an item, another player. the server sends where on the body it
    // is; the client entity is put exactly there on the body as it is drawn this frame, so hitbox, model
    // and picking are one place. vanilla's world-space packets for it are held back meanwhile (they lag a
    // fast body by ticks and fought the old render-only offset, flipping the hitbox between two spots)
    public static boolean framed(Entity entity) {
        Minecraft mc = Minecraft.getInstance();
        if (entity == mc.player || entity.isPassenger() || !entity.level().isClientSide()) return false;
        KenderStanders.Sample sample = STANDERS.sample(entity.getId(), System.nanoTime());
        return sample != null && KenderClientState.getById(sample.body()) != null;
    }

    /** Puts every carried entity on its body as drawn at {@code partialTick}; runs before each pick. */
    public static void placeFramed(float partialTick) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        long now = System.nanoTime();
        STANDERS.expire(now, KontraRideClient::unframe);
        for (int id : STANDERS.ids()) {
            Entity entity = mc.level.getEntity(id);
            if (entity == null || entity == mc.player || entity.isPassenger()) continue;
            KenderStanders.Sample sample = STANDERS.sample(id, now);
            if (sample == null) continue;
            var frame = drawnFrame(sample.body(), partialTick);
            if (frame == null) continue;
            Vec3 at = frame.toWorld(sample.local());
            if (!com.koper.koper_lib.physics.KontraFrame.finite(at)) continue;
            if (entity instanceof net.minecraft.world.entity.decoration.BlockAttachedEntity) {
                // setPos would snap a painting or frame onto the world block grid
                var box = entity.getBoundingBox();
                entity.setPosRaw(at.x, at.y, at.z);
                entity.setBoundingBox(box.move(at.subtract(box.getCenter())));
            } else entity.setPos(at);
            // drawn exactly here whatever the partial tick: the frame's own interpolation already happened
            entity.xo = entity.xOld = at.x;
            entity.yo = entity.yOld = at.y;
            entity.zo = entity.zOld = at.z;
        }
    }

    // how far a carried entity walked on its body in the last server tick, for its walk animation.
    // its world movement is mostly the body's, and a pig riding a car is not running
    public static double framedStep(Entity entity) {
        KenderStanders.Sample sample = STANDERS.sample(entity.getId(), System.nanoTime());
        return sample == null ? -1.0 : sample.stepPerTick();
    }

    /** Position of a carried entity in its body's frame as the client draws the body, or null. */
    public static Vec3 drawnLocal(Entity entity, float partialTick) {
        KenderStanders.Sample sample = STANDERS.sample(entity.getId(), System.nanoTime());
        if (sample == null) return null;
        var frame = drawnFrame(sample.body(), partialTick);
        return frame == null ? null : frame.toLocal(entity.position());
    }

    // the entity stays where the body last put it, which is where the server has it. the vanilla position
    // held back while it rode is ticks old and behind a moving body: going there threw a released villager
    // backwards (owner report). the next vanilla packets take it on from here
    private static void unframe(int id) {
        Vec3 stale = VANILLA_TARGET.remove(id);
        Minecraft mc = Minecraft.getInstance();
        Entity entity = mc.level == null ? null : mc.level.getEntity(id);
        if (entity != null) com.koper.koper_lib.physics.carry.KhysCarryTrace.event(true, "unframe", id, 0,
            stale == null ? "no held vanilla position" : String.format(java.util.Locale.ROOT, "held vanilla position %.2f away, dropped", entity.position().distanceTo(stale)));
    }

    private static com.koper.koper_lib.physics.KontraFrame drawnFrame(long body, float partialTick) {
        KenderClientState.KontraRenderData k = KenderClientState.getById(body);
        if (k == null || k.currPos == null || k.currRot == null) return null;
        float[] p0 = k.prevPos != null ? k.prevPos : k.currPos, r0 = k.prevRot != null ? k.prevRot : k.currRot;
        float t = Math.max(0f, Math.min(1f, partialTick));
        var q = new org.joml.Quaterniond(r0[0], r0[1], r0[2], r0[3])
            .slerp(new org.joml.Quaterniond(k.currRot[0], k.currRot[1], k.currRot[2], k.currRot[3]), t);
        Vec3 o = new Vec3(p0[0] + (k.currPos[0] - p0[0]) * t, p0[1] + (k.currPos[1] - p0[1]) * t, p0[2] + (k.currPos[2] - p0[2]) * t);
        return new com.koper.koper_lib.physics.KontraFrame(o, q, Vec3.ZERO, Vec3.ZERO, Vec3.ZERO, 0);
    }

    public static double renderRideCameraDistance(Entity entity) {
        Minecraft mc = Minecraft.getInstance();
        if (!(entity instanceof LocalPlayer player) || player != mc.player || !isRideLocked(player))
            return 0.0;
        KenderClientState.KontraRenderData k = visualKontraFor(player, System.nanoTime());
        if (k == null)
            return 0.0;
        double radius = Math.sqrt(k.obbHalfX * k.obbHalfX + k.obbHalfY * k.obbHalfY + k.obbHalfZ * k.obbHalfZ);
        return Math.max(4.0, Math.min(24.0, radius * 1.25 + 2.0));
    }

    private static KenderClientState.KontraRenderData visualKontraFor(LocalPlayer player, long nowNs) {
        KontraGlue.Mind m = KontraGlue.mind(player);
        if (m.deckId != 0L && (isRideLocked(player) || nowNs - m.lastRideNanos <= VISUAL_GRACE_NANOS)) {
            KenderClientState.KontraRenderData k = KenderClientState.getById(m.deckId);
            if (k != null)
                return k;
        }
        return null;
    }

    public static void cameraMode(String id) {
        cameraMode = CameraMode.byId(id);
    }

    public static CameraMode cameraMode() {
        return cameraMode;
    }

    public static KeyMapping cameraModeKey() {
        return CAMERA_MODE_KEY;
    }

    private static void tickCameraKey(Minecraft mc) {
        while (CAMERA_MODE_KEY.consumeClick()) {
            cameraMode = cameraMode.next();
            com.koper.koper_lib.physics.KhysicsConfig.get().kontraCameraMode = cameraMode.id();
            com.koper.koper_lib.physics.KhysicsConfig.save();
            if (mc.player != null) {
                mc.gui.hud.setOverlayMessage(Component.literal("Kontra camera: " + cameraMode.label()), false);
            }
        }
    }

    private static void tickDebugHud(Minecraft mc) {
        if (!KoperLibConfig.get().debugMode || mc.player == null)
            return;
        long now = System.nanoTime();
        if (now - lastDebugHudNanos < 250_000_000L)
            return;
        lastDebugHudNanos = now;

        LocalPlayer p = mc.player;
        KontraGlue.Mind m = KontraGlue.mind(p);
        Vec3 vel = p.getDeltaMovement();
        long ageMs = m.lastRideNanos == 0L ? -1L : Math.max(0L, (now - m.lastRideNanos) / 1_000_000L);
        double[] up = m.deckRot != null ? fwdRot(0.0, 1.0, 0.0, m.deckRot) : null;
        String text = String.format(Locale.ROOT,
                "Kontra ride=%d lost=%d up=%s inh=%.3f %.3f %.3f cam=%s ground=%s age=%dms vel=%.3f %.3f %.3f",
                m.deckId, m.lostTicks, formatVec(up), m.fedX, m.fedY, m.fedZ,
                cameraMode.label(), p.onGround() ? "Y" : "N", ageMs, vel.x, vel.y, vel.z);
        mc.gui.hud.setOverlayMessage(Component.literal(text), false);
    }

    private static String formatVec(double[] v) {
        if (v == null || v.length < 3)
            return "-";
        return String.format(Locale.ROOT, "%.2f,%.2f,%.2f", v[0], v[1], v[2]);
    }

    // gathers nearby non-parked kontras as OBB solids and runs the SAT solve.
    // called from inside Entity.move via the collide redirect — delta already
    // carries the inherited platform motion, this only clamps it.
    public static KontraRide.Ride clamp(Entity entity, Vec3 worldDelta) {
        // dropped items and orbs are simulated by the client too: without the decks in their move they
        // fell through the body until the server's next correction lifted them back up
        LocalPlayer player = entity instanceof LocalPlayer lp ? lp : null;
        if (player == null && !(entity instanceof net.minecraft.world.entity.item.ItemEntity)
                && !(entity instanceof net.minecraft.world.entity.ExperienceOrb))
            return null;
        if (KenderClientState.isEmpty())
            return null;
        KontraGlue.Mind mind = KontraGlue.mind(entity);
        boolean stickFlight = player != null && isStickFlying(player);
        if (player != null && (isPilotLocked(player) || stickFlight) && mind.deckId != 0L
                && KontraRide.IGNORE_KONTRA.get() != mind.deckId) {
            // pilot steers, legs stay put: drop the pilot's own HORIZONTAL walk and run the
            // normal solve with carry + gravity. the old frozen-position hack (Ride=ZERO)
            // skipped grounding entirely — un-crouching left you with zero velocity and a
            // stale state, and off the deck you went.
            // stick flight drops own Y too — space/shift belong to the SHIP, jumping and
            // crouch-hopping on the deck mid-flight was peak clownery
            double fx = 0.0, fy = worldDelta.y, fz = 0.0;
            if (mind.fedTick == player.tickCount && !mind.fedSpent) {
                fx = mind.fedX;
                fz = mind.fedZ;
                if (stickFlight) fy = mind.fedY;
            }
            worldDelta = new Vec3(fx, fy, fz);
        }
        AABB box = entity.getBoundingBox();
        double ex = (box.minX + box.maxX) * 0.5, ey = (box.minY + box.maxY) * 0.5, ez = (box.minZ + box.maxZ) * 0.5;
        double ehx = (box.maxX - box.minX) * 0.5, ehy = (box.maxY - box.minY) * 0.5, ehz = (box.maxZ - box.minZ) * 0.5;
        var carryMind=KontraGlue.mind(entity);
        Vec3 carry=carryMind.fedCarry && KontraGlue.fastCarry(entity)?new Vec3(carryMind.fedX,carryMind.fedY,carryMind.fedZ):Vec3.ZERO;
        ex+=carry.x; ey+=carry.y; ez+=carry.z;
        double ownLength=worldDelta.subtract(carry).length();
        double cullR = Math.max(ehx, Math.max(ehy, ehz)) + 1.5 + ownLength;
        double cullSq = (cullR + 1.0) * (cullR + 1.0);

        List<KontraRide.KItem> ks = new ArrayList<>();
        long ignore = KontraRide.IGNORE_KONTRA.get();
        for (var k : KenderClientState.all()) {
            if (ignore != 0L && k.id == ignore)
                continue;
            if (k.aligned)
                continue; // real solid blocks while parked — vanilla collide handles it
            // PACKET pose — the same one the glue computed inherited from. mixing in the
            // render-interpolated pose = two kontra positions inside one tick = dropped rides
            float[] pos = k.currPos;
            float[] rot = k.currRot;
            if (pos == null || rot == null)
                continue;
            double dx = ex - pos[0], dy = ey - pos[1], dz = ez - pos[2];
            double kr = Math.sqrt(k.obbHalfX * k.obbHalfX + k.obbHalfY * k.obbHalfY + k.obbHalfZ * k.obbHalfZ);
            double reach = kr + 2.0 + ownLength;
            if (dx * dx + dy * dy + dz * dz > reach * reach)
                continue;
            double[] le = invRot(ex - pos[0], ey - pos[1], ez - pos[2], rot);

            List<VoxelShape> shapes = new ArrayList<>();
            // a titan's blocks around the player, not all of them, every client tick per player
            int[] near = k.states.length >= 2048 && cullSq < 48 * 48 ? cellsNear(k, le, Math.sqrt(cullSq)) : null;
            int n = near != null ? near.length : k.offsets.length / 3;
            for (int walk = 0; walk < n; walk++) {
                int i = near != null ? near[walk] : walk;
                float ox = k.offsets[i * 3], oy = k.offsets[i * 3 + 1], oz = k.offsets[i * 3 + 2];
                double ddx = ox - le[0], ddy = oy - le[1], ddz = oz - le[2];
                if (ddx * ddx + ddy * ddy + ddz * ddz > cullSq)
                    continue;
                BlockState bs = k.states != null && i < k.states.length ? k.states[i] : null;
                var localPos = new net.minecraft.core.BlockPos(
                    k.locals[i * 3], k.locals[i * 3 + 1], k.locals[i * 3 + 2]);
                List<AABB> subs = bs != null
                    ? KhysShapeCache.get(bs, k.localData.get(localPos)) : KhysShapeCache.FULL_CUBE;
                var dynamic = com.koper.koper_lib.compat.create.KoperCreateCollisionShapes.forBody(entity, k.id, localPos, bs);
                if (dynamic != null) subs = dynamic;
                for (AABB s : subs)
                    shapes.add(Shapes.create(s.move(ox - 0.5, oy - 0.5, oz - 0.5)));
            }
            if (!shapes.isEmpty())
                ks.add(new KontraRide.KItem(k.id, pos, rot, shapes));
        }
        if (ks.isEmpty())
            return null;
        return KontraRide.resolveWithSideDepen(entity, box, worldDelta, ks, 0.18);
    }

    private static int[] cellsNear(KenderClientState.KontraRenderData k, double[] at, double reach) {
        it.unimi.dsi.fastutil.ints.IntArrayList found = new it.unimi.dsi.fastutil.ints.IntArrayList();
        var cell = new net.minecraft.core.BlockPos.MutableBlockPos();
        int r = (int)Math.ceil(reach) + 1;
        int cx = (int)Math.round(at[0]), cy = (int)Math.round(at[1]), cz = (int)Math.round(at[2]);
        for (int x = cx - r; x <= cx + r; x++) for (int y = cy - r; y <= cy + r; y++) for (int z = cz - r; z <= cz + r; z++) {
            Integer index = k.indicesByLocal.get(cell.set(x, y, z));
            if (index != null) found.add((int)index);
        }
        return found.toIntArray();
    }

    private static boolean isRideLocked(LocalPlayer player) {
        return player != null && player.isShiftKeyDown() && KontraGlue.mind(player).deckId != 0L
                && holdsPilotItem(player);
    }

    private static boolean isPilotLocked(LocalPlayer player) {
        return isRideLocked(player);
    }

    private static boolean holdsPilotItem(LocalPlayer player) {
        if (player == null)
            return false;
        var held = player.getMainHandItem();
        return held.getItem() instanceof KhysicsWand || held.is(HELM);
    }

    // flight stick welds you the moment you hold it on deck — WASD belongs to the ship then.
    // swap the hotbar slot to walk around, no crouch ceremony
    private static boolean isStickFlying(LocalPlayer player) {
        return player != null
                && player.getMainHandItem().getItem() instanceof com.koper.koper_lib.physics.KhysFlightStick;
    }

    private static float[] smoothRideRot(long id, float[] target, long nowNs) {
        if (target == null || target.length < 4)
            return null;
        if (smoothRideRot == null || smoothRideRotId != id) {
            smoothRideRot = new float[] { 0f, 0f, 0f, 1f };
            smoothRideRotId = id;
            smoothRideRotNanos = nowNs - 50_000_000L;
        }
        double dt = smoothRideRotNanos == 0L ? 0.05 : Math.max(0.0, (nowNs - smoothRideRotNanos) / 1.0e9);
        smoothRideRotNanos = nowNs;
        float alpha = (float) Math.max(0.0, Math.min(1.0, 1.0 - Math.exp(-(dt * 1.0e9) / ROT_SMOOTH_NANOS)));
        smoothRideRot = slerp(smoothRideRot, target, alpha);
        return smoothRideRot.clone();
    }

    private static float[] slerp(float[] from, float[] toRaw, float alpha) {
        float[] to = normalize(toRaw.clone());
        float dot = from[0] * to[0] + from[1] * to[1] + from[2] * to[2] + from[3] * to[3];
        if (dot < 0.0f) {
            dot = -dot;
            to[0] = -to[0];
            to[1] = -to[1];
            to[2] = -to[2];
            to[3] = -to[3];
        }
        float s0;
        float s1;
        if (dot > 0.9995f) {
            s0 = 1.0f - alpha;
            s1 = alpha;
        } else {
            dot = Math.max(0.0f, Math.min(1.0f, dot));
            double theta0 = Math.acos(dot);
            double theta = theta0 * alpha;
            double sinTheta = Math.sin(theta);
            double sinTheta0 = Math.sin(theta0);
            s0 = (float) (Math.cos(theta) - dot * sinTheta / sinTheta0);
            s1 = (float) (sinTheta / sinTheta0);
        }
        return normalize(new float[] {
                from[0] * s0 + to[0] * s1,
                from[1] * s0 + to[1] * s1,
                from[2] * s0 + to[2] * s1,
                from[3] * s0 + to[3] * s1
        });
    }

    private static float[] normalize(float[] q) {
        float len = (float) Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (len < 1.0e-6f)
            return new float[] { 0f, 0f, 0f, 1f };
        q[0] /= len;
        q[1] /= len;
        q[2] /= len;
        q[3] /= len;
        return q;
    }

    private static double[] invRot(double x, double y, double z, float[] q) {
        return rot(x, y, z, -q[0], -q[1], -q[2], q[3]);
    }

    private static double[] fwdRot(double x, double y, double z, float[] q) {
        return rot(x, y, z, q[0], q[1], q[2], q[3]);
    }

    private static double[] rot(double x, double y, double z, double qx, double qy, double qz, double qw) {
        double tx = 2 * (qy * z - qz * y), ty = 2 * (qz * x - qx * z), tz = 2 * (qx * y - qy * x);
        return new double[] { x + qw * tx + qy * tz - qz * ty, y + qw * ty + qz * tx - qx * tz,
                z + qw * tz + qx * ty - qy * tx };
    }

}
