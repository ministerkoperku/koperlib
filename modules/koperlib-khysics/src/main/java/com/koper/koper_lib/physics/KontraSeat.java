package com.koper.koper_lib.physics;

import com.koper.koper_lib.network.KontraMotionServer;
import com.koper.koper_lib.physics.query.KontraBoxProbe;
import net.minecraft.core.Direction;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.Vec3;

// the official kontra seat — an invisible mount pinned to a kontraktion at LOCAL coords.
// rides the body through every rotation, the player never slides off. addons spawn one via
// KoperPhys.spawnSeat and startRiding it; input reading stays on the addon (getLastClientInput).
// not saved to disk — kontra ids change on restore, addons respawn seats in ON_SPAWN.
public class KontraSeat extends Entity implements com.koper.koper_lib.api.core.KoperRiderPose {

    public static final EntityType<KontraSeat> TYPE = EntityType.Builder
        .<KontraSeat>of(KontraSeat::new, MobCategory.MISC)
        .sized(0.5f, 0.35f)
        .fireImmune()
        .build(net.minecraft.resources.ResourceKey.create(
            net.minecraft.core.registries.Registries.ENTITY_TYPE,
            net.minecraft.resources.Identifier.fromNamespaceAndPath("koperlib", "kontra_seat")));

    private static final EntityDataAccessor<Long>  KONTRA = SynchedEntityData.defineId(KontraSeat.class, EntityDataSerializers.LONG);
    private static final EntityDataAccessor<Float> LX = SynchedEntityData.defineId(KontraSeat.class, EntityDataSerializers.FLOAT);
    private static final EntityDataAccessor<Float> LY = SynchedEntityData.defineId(KontraSeat.class, EntityDataSerializers.FLOAT);
    private static final EntityDataAccessor<Float> LZ = SynchedEntityData.defineId(KontraSeat.class, EntityDataSerializers.FLOAT);
    // where the rider sits, from the seat entity, in the body's own axes; and the pose it is drawn in
    private static final EntityDataAccessor<org.joml.Vector3fc> RIDER = SynchedEntityData.defineId(KontraSeat.class, EntityDataSerializers.VECTOR3);
    private static final EntityDataAccessor<String> RIDER_MODEL = SynchedEntityData.defineId(KontraSeat.class, EntityDataSerializers.STRING);
    private static final EntityDataAccessor<String> RIDER_CLIP = SynchedEntityData.defineId(KontraSeat.class, EntityDataSerializers.STRING);
    // the way the rider's body faces in the body's axes, as a yaw in degrees; NaN = free, vanilla
    private static final EntityDataAccessor<Float> RIDER_YAW = SynchedEntityData.defineId(KontraSeat.class, EntityDataSerializers.FLOAT);
    // how far the head turns from the locked body before the body follows (no owl heads)
    private static final float RIDER_HEAD_TURN = 100f;

    public KontraSeat(EntityType<?> type, Level level) {
        super(type, level);
        this.noPhysics = true;
        setNoGravity(true);
    }

    public void bindTo(long kontraId, float lx, float ly, float lz) {
        entityData.set(KONTRA, kontraId);
        entityData.set(LX, lx);
        entityData.set(LY, ly);
        entityData.set(LZ, lz);
    }

    public long kontraId() { return entityData.get(KONTRA); }

    /** Called with the rider and the seat's position when a seat comes back from disk bound to no body. */
    public static java.util.function.BiConsumer<Entity, Vec3> ORPHANED_RIDER = (rider, where) -> {};

    /** Entity tag: the seat stands in for another mod's chair and goes once its last rider gets up. */
    public static final String DROP_WHEN_EMPTY = "koperlib.drop_when_empty";
    private static final Pose[] DISMOUNT_POSES = {Pose.STANDING, Pose.CROUCHING, Pose.SWIMMING};
    private static final Direction[] DISMOUNT_DIRECTIONS = {
        Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST, Direction.UP
    };
    private boolean discardAfterDismount;
    /** Players whose exit the carry session placed in the body's frame: their vanilla world teleport is skipped once. */
    public static final java.util.Set<java.util.UUID> CARRIED_EXIT = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Override
    protected void removePassenger(Entity passenger) {
        com.koper.koper_lib.api.core.KoperRec.log("seat-exit", () -> "tick=" + level().getGameTime()
            + " body=" + kontraId() + " seat=" + position() + " rider=" + passenger.position()
            + " velocity=" + passenger.getDeltaMovement() + " client=" + level().isClientSide());
        super.removePassenger(passenger);
        // LivingEntity asks for a dismount spot after removal, if the mount still exists.
        if (!level().isClientSide() && !isVehicle() && entityTags().contains(DROP_WHEN_EMPTY))
            discardAfterDismount = true;
    }

    @Override
    public Vec3 getDismountLocationForPassenger(LivingEntity passenger) {
        if (!(level() instanceof ServerLevel level)) return passenger.position();
        // owner 2026-12-10: off the seat of a flying plane he landed outside the cabin. the seat and its
        // rider were placed from the pose of a tick or two ago, a block behind at 12 b/s and almost four at
        // 38, so the search started behind the back wall and found air out there. start from where the
        // seat is on the body now
        // (the rider is already off the passenger list here, so it is put on the seat the way positionRider would)
        syncServerPose();
        Vec3 feet = getPassengerRidingPosition(passenger).subtract(passenger.getVehicleAttachmentPoint(this));
        if (!KontraFrame.finite(feet)) feet = passenger.position();
        Vec3 exit = findDismount(level, passenger, feet);
        // owner 2026-12-10, still out of the cabin: the exit was right, but vanilla teleports the player there
        // in world space, and the client sees the plane a few ticks behind the server. it turned that world
        // spot into a spot four blocks ahead of the cabin and reported it back. with the carry session
        // holding the exit, the client is put there in its own view of the body (KontraDismountMixin)
        if (passenger instanceof ServerPlayer player && KontraMotionServer.rebaseDismount(player, kontraId(), exit))
            CARRIED_EXIT.add(player.getUUID());
        return exit;
    }

    // owner 2026-11-24: off a seat on a wagon with a roof he came down crawling, room or not. a seated
    // rider's feet sit half a block in the floor, the old search stepped by quarters and took the first
    // pose that fitted, so it never landed on the floor and settled for a crawl gap on top of the next
    // block. now: every spot round the seat raised onto what it stands on, standing anywhere first, then
    // crouching, a crawl only when nothing else fits
    private static Vec3 findDismount(ServerLevel level, LivingEntity passenger, Vec3 feet) {
        java.util.List<Vec3> spots = new java.util.ArrayList<>();
        spots.add(feet);
        for (double step = 0.25; step <= 1.5; step += 0.25)
            for (Direction direction : Direction.Plane.HORIZONTAL)
                spots.add(feet.add(direction.getUnitVec3().scale(step)));
        // a spot with something under the feet first: an open side of a wagon is air at seat height, and
        // the old search dropped him out there, under the bogeys
        for (boolean needFloor : new boolean[] {true, false})
            for (Pose pose : DISMOUNT_POSES)
                for (Vec3 spot : spots)
                    for (double lift = 0; lift <= 1.0; lift += 0.0625) {
                        Vec3 at = spot.add(0, lift, 0);
                        if (!fits(level, passenger, pose, at) || needFloor && !standsOn(level, passenger, pose, at)) continue;
                        passenger.setPose(pose);
                        return at;
                    }
        // nothing round the seat: straight down or up, the old way
        for (double step = 0.25; step <= 1.5; step += 0.25)
            for (Direction direction : DISMOUNT_DIRECTIONS)
                for (Pose pose : DISMOUNT_POSES) {
                    Vec3 at = feet.add(direction.getUnitVec3().scale(step));
                    if (!fits(level, passenger, pose, at)) continue;
                    passenger.setPose(pose);
                    return at;
                }
        return feet;
    }

    // something solid within a few pixels under the feet, in the world or on a body
    private static boolean standsOn(ServerLevel level, LivingEntity passenger, Pose pose, Vec3 feet) {
        var box = passenger.getDimensions(pose).makeBoundingBox(feet).deflate(1.0e-4);
        var under = new net.minecraft.world.phys.AABB(box.minX, box.minY - 0.2, box.minZ, box.maxX, box.minY, box.maxZ);
        return !level.noCollision(passenger, under) || KontraBoxProbe.blockedOnServer(level, under);
    }

    private static boolean fits(ServerLevel level, LivingEntity passenger, Pose pose, Vec3 feet) {
        var box = passenger.getDimensions(pose).makeBoundingBox(feet).deflate(1.0e-4);
        return level.noCollision(passenger, box) && !KontraBoxProbe.blockedOnServer(level, box);
    }

    /** Rider offset from the seat entity in the body's axes, and the player animation it sits in (empty: vanilla). */
    public KontraSeat riderPose(float ox, float oy, float oz, String model, String clip) {
        entityData.set(RIDER, new org.joml.Vector3f(ox, oy, oz));
        entityData.set(RIDER_MODEL, model == null ? "" : model);
        entityData.set(RIDER_CLIP, clip == null ? "" : clip);
        return this;
    }

    /**
     * Locks the rider's body to face this way in the body's axes (a direction's yaw in degrees), so it
     * turns with the vehicle and not with the camera. NaN lets it turn freely again.
     */
    public KontraSeat riderYaw(float localYaw) {
        entityData.set(RIDER_YAW, localYaw);
        return this;
    }

    public float riderYaw() { return entityData.get(RIDER_YAW); }

    // owner 2026-11-27: at a helm the standing rider spun with the camera. the body is held to the seat's
    // facing turned with the vehicle; only a look further back than RIDER_HEAD_TURN drags it along
    @Override
    protected void positionRider(Entity passenger, Entity.MoveFunction move) {
        super.positionRider(passenger, move);
        float local = entityData.get(RIDER_YAW);
        if (Float.isNaN(local) || !(passenger instanceof LivingEntity living)) return;
        float[] rot = level().isClientSide() ? clientRot() : KoperPhys.getCachedRot(kontraId());
        float yaw = local;
        if (rot != null) {
            float rad = (float) Math.toRadians(local);
            float[] w = rotate(-(float) Math.sin(rad), 0f, (float) Math.cos(rad), rot);
            if (w[0] * w[0] + w[2] * w[2] > 1e-4f) yaw = (float) Math.toDegrees(Math.atan2(-w[0], w[2]));
        }
        float off = net.minecraft.util.Mth.wrapDegrees(living.getYHeadRot() - yaw);
        if (off > RIDER_HEAD_TURN) yaw += off - RIDER_HEAD_TURN;
        else if (off < -RIDER_HEAD_TURN) yaw += off + RIDER_HEAD_TURN;
        living.setYBodyRot(yaw);
    }

    @Override public String koperRiderModel() { return entityData.get(RIDER_MODEL); }
    @Override public String koperRiderClip() { return entityData.get(RIDER_CLIP); }

    @Override
    protected net.minecraft.world.phys.Vec3 getPassengerAttachmentPoint(Entity passenger,
            net.minecraft.world.entity.EntityDimensions dimensions, float scale) {
        net.minecraft.world.phys.Vec3 base = super.getPassengerAttachmentPoint(passenger, dimensions, scale);
        org.joml.Vector3fc o = entityData.get(RIDER);
        if (o.x() == 0f && o.y() == 0f && o.z() == 0f) return base;
        float[] rot = level().isClientSide() ? clientRot() : KoperPhys.getCachedRot(kontraId());
        float[] w = rot == null ? new float[]{o.x(), o.y(), o.z()} : rotate(o.x(), o.y(), o.z(), rot);
        return base.add(w[0], w[1], w[2]);
    }

    private float[] clientRot() {
        var peek = KontraGlue.CLIENT_POSE;
        float[] pose = peek != null ? peek.apply(kontraId()) : null;
        return pose == null ? null : new float[]{ pose[3], pose[4], pose[5], pose[6] };
    }

    // 0 = vanilla, sneak drops you off right away. >0 = sneak is a control (down, brake, whatever the
    // vehicle wants) and only holding it this many ticks gets you off. server side only, not synced
    private int sneakOffTicks;
    private int sneakHeld;

    public KontraSeat sneakToLeave(int holdTicks) { sneakOffTicks = Math.max(0, holdTicks); return this; }
    public int sneakHoldTicks() { return sneakOffTicks; }

    // KontraSeatSneakMixin asks this instead of vanilla's "shift pressed = off"
    public boolean letsGoOf(net.minecraft.world.entity.player.Player player) {
        return sneakOffTicks == 0 ? player.isShiftKeyDown() : sneakHeld >= sneakOffTicks;
    }

    // the rider's keys, straight off their last input packet. null = empty seat or not a player
    public record PilotInput(float forward, float strafe, boolean jump, boolean sneak, boolean sprint) {
        // +1 up, -1 down, 0 neither or both
        public float lift() { return jump == sneak ? 0f : jump ? 1f : -1f; }
    }

    public PilotInput pilotInput() {
        if (!(getFirstPassenger() instanceof net.minecraft.server.level.ServerPlayer p)) return null;
        var in = p.getLastClientInput();
        if (in == null) return null;
        float forward = in.forward() == in.backward() ? 0f : in.forward() ? 1f : -1f;
        float strafe = in.left() == in.right() ? 0f : in.left() ? 1f : -1f;
        return new PilotInput(forward, strafe, in.jump(), in.shift(), in.sprint());
    }
    public float[] localPos() { return new float[]{ entityData.get(LX), entityData.get(LY), entityData.get(LZ) }; }

    @Override
    public void tick() {
        super.tick();
        if (discardAfterDismount && !isVehicle()) {
            discard();
            return;
        }
        long id = kontraId();
        if (id == 0L) {
            // vanilla saves a player's vehicle with the player (RootVehicle) even when the vehicle
            // itself is never saved. after a restart that brought this seat back bound to nothing:
            // it stood where the car was and its rider sat on it while the car drove off
            if (!level().isClientSide()) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[KontraSeat] a seat came back from disk bound to no body at {}, its rider gets off", blockPosition());
                Entity rider = getFirstPassenger();
                Vec3 where = position();
                ejectPassengers();
                discard();
                // an addon can sit the rider back down once the body it rode is restored
                // a rider KontraRiderMemory is putting back gets the body's spot from it, not this stale one
                if (rider != null && !KontraRiderMemory.restoring(rider)) ORPHANED_RIDER.accept(rider, where);
            }
            return;
        }

        float[] pos, rot;
        if (level().isClientSide()) {
            var peek = KontraGlue.CLIENT_POSE;
            float[] pose = peek != null ? peek.apply(id) : null;
            if (pose == null) return; // not synced yet — hold position, server will correct us
            pos = new float[]{ pose[0], pose[1], pose[2] };
            rot = new float[]{ pose[3], pose[4], pose[5], pose[6] };
        } else {
            sneakHeld = getFirstPassenger() instanceof net.minecraft.world.entity.player.Player rider
                && rider.isShiftKeyDown() ? sneakHeld + 1 : 0;
            pos = KoperPhys.getCachedPos(id);
            rot = KoperPhys.getCachedRot(id);
            if (pos == null || rot == null) { // kontra died under us — let the riders drop free
                ejectPassengers();
                discard();
                return;
            }
        }
        float[] w = rotate(entityData.get(LX), entityData.get(LY), entityData.get(LZ), rot);
        setPos(pos[0] + w[0], pos[1] + w[1], pos[2] + w[2]);
    }

    public void syncServerPose() {
        if(level().isClientSide()) return;
        float[] pos=KoperPhys.getCachedPos(kontraId()),rot=KoperPhys.getCachedRot(kontraId());
        if(pos==null || rot==null) return;
        float[] p=localPos(),w=rotate(p[0],p[1],p[2],rot);
        setPos(pos[0]+w[0],pos[1]+w[1],pos[2]+w[2]);
        for(var passenger:getPassengers()) positionRider(passenger);
    }

    // quat * v — tiny and local, the client has no KoperPhys math to borrow
    private static float[] rotate(float x, float y, float z, float[] q) {
        float qx = q[0], qy = q[1], qz = q[2], qw = q[3];
        float tx = 2f * (qy * z - qz * y);
        float ty = 2f * (qz * x - qx * z);
        float tz = 2f * (qx * y - qy * x);
        return new float[]{
            x + qw * tx + qy * tz - qz * ty,
            y + qw * ty + qz * tx - qx * tz,
            z + qw * tz + qx * ty - qy * tx,
        };
    }

    @Override protected void defineSynchedData(SynchedEntityData.Builder b) {
        b.define(KONTRA, 0L);
        b.define(LX, 0f);
        b.define(LY, 0f);
        b.define(LZ, 0f);
        b.define(RIDER, new org.joml.Vector3f());
        b.define(RIDER_MODEL, "");
        b.define(RIDER_CLIP, "");
        b.define(RIDER_YAW, Float.NaN);
    }

    @Override protected boolean canAddPassenger(Entity e) { return getPassengers().isEmpty(); }
    @Override public boolean shouldBeSaved() { return false; }
    @Override public boolean isPickable() { return false; }
    @Override public boolean hurtServer(ServerLevel level, DamageSource src, float amount) { return false; }
    @Override protected void readAdditionalSaveData(ValueInput in) {}
    @Override protected void addAdditionalSaveData(ValueOutput out) {}
}
