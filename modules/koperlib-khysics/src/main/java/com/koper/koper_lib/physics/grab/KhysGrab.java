package com.koper.koper_lib.physics.grab;

import com.koper.koper_lib.physics.KhysicsConfig;
import com.koper.koper_lib.physics.KontraEntry;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.KoperPhysicsEvents;
import com.koper.koper_lib.physics.body.KhysBody;
import com.koper.koper_lib.physics.body.KhysBodyState;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A player holds a physics body by the point they grabbed. A spring pulls that point toward a spot in
 * front of their eyes. The spring's force is capped at what a player can lift, so a light body floats
 * in the hand and a heavy one drags behind. Left click throws it, right click puts a small one in the
 * inventory as its blocks.
 *
 * The spring runs as a pusher on the physics thread; the server tick only moves the target spot.
 */
public final class KhysGrab {
    static final String PUSHER = "koperlib:grab";
    // the grabbed point follows the target like a stiff, well damped spring (1/s², 1/s)
    static final double STIFFNESS = 60.0;
    static final double DAMPING = 14.0;
    static final double MIN_REACH = 1.5, MAX_REACH = 4.5;
    // grip breaks when the point is this far from where the hand wants it (wedged, or pulled into a wall)
    static final double BREAK_DISTANCE = 6.0;
    static final double THROW_SPEED = 14.0;
    public static final int POCKET_SIZE = 2;

    private static final Map<UUID, Hold> HOLDS = new ConcurrentHashMap<>();

    private KhysGrab() {}

    /** One player's grip: which body, the point held in the body's own frame, and where the hand is. */
    static final class Hold {
        final ServerPlayer player;
        final long body;
        final Vector3d anchor;
        // a script may move the hand nearer or further (koper.grab.reach) and make it stronger
        volatile double reach;
        volatile double strength = 1.0;
        // a hold a script runs (a gravity gun) keeps its body however far it lags behind the hand;
        // only the grab key breaks on distance, for a body wedged behind a wall
        volatile boolean keep;
        // written on the server thread, read by the pusher on the physics thread
        volatile double tx, ty, tz;
        volatile boolean lifts;

        Hold(ServerPlayer player, long body, Vector3d anchor, double reach) {
            this.player = player;
            this.body = body;
            this.anchor = anchor;
            this.reach = reach;
        }
    }

    /** Holds of a closed world: its players and bodies are gone, and body ids start over. */
    public static void clear() { HOLDS.clear(); }

    // KhysBody.of is null once the body is gone
    private static boolean alive(KhysBody body) { return body != null && body.alive(); }

    public static void install() {
        ServerTickEvents.END_SERVER_TICK.register(KhysGrab::tick);
        KoperPhysicsEvents.ON_DESTROY.add(id -> HOLDS.values().removeIf(h -> h.body == id));
    }

    // nearest and furthest a script can put a held body; the grab key itself stays at arm's length
    public static final double SCRIPT_MIN_REACH = 1.0, SCRIPT_MAX_REACH = 12.0;

    /** Distance of the hand from the eyes, -1 when nothing is held. */
    public static double reach(ServerPlayer player) {
        Hold h = HOLDS.get(player.getUUID());
        return h == null ? -1 : h.reach;
    }

    public static double setReach(ServerPlayer player, double reach) {
        Hold h = HOLDS.get(player.getUUID());
        if (h == null) return -1;
        h.reach = Math.max(SCRIPT_MIN_REACH, Math.min(SCRIPT_MAX_REACH, reach));
        return h.reach;
    }

    /** How strong the hold is, 1 for the grab key's. -1 when nothing is held. */
    public static double strength(ServerPlayer player) {
        Hold h = HOLDS.get(player.getUUID());
        return h == null ? -1 : h.strength;
    }

    public static double setStrength(ServerPlayer player, double strength) {
        Hold h = HOLDS.get(player.getUUID());
        if (h == null) return -1;
        h.strength = Math.max(0.25, Math.min(Math.max(1.0, KhysicsConfig.get().grabMaxStrength), strength));
        return h.strength;
    }

    /** Whether the hold survives the body lagging far behind the hand (script holds do). */
    public static void setKeep(ServerPlayer player, boolean keep) {
        Hold h = HOLDS.get(player.getUUID());
        if (h != null) h.keep = keep;
    }

    /** The held point in the body's own frame, null when nothing is held. */
    public static Vector3d gripLocal(ServerPlayer player) {
        Hold h = HOLDS.get(player.getUUID());
        return h == null ? null : new Vector3d(h.anchor);
    }

    public static boolean holding(ServerPlayer player) {
        return HOLDS.containsKey(player.getUUID());
    }

    public static long heldBody(ServerPlayer player) {
        Hold h = HOLDS.get(player.getUUID());
        return h == null ? -1 : h.body;
    }

    /** Grab body {@code id} at a world point on it. Returns why it was refused, or null when it is held. */
    public static String start(ServerPlayer player, long id, Vec3 worldPoint) {
        var cfg = KhysicsConfig.get();
        if (!cfg.playerGrab) return "Grabbing is off on this server";
        if (player.isSpectator() || player.isPassenger()) return "Can't grab from here";
        KhysBody body = KhysBody.of(id);
        if (!alive(body)) return "Nothing to grab";
        KhysBodyState state = body.state();
        if (state.parked()) return "This build is parked";
        double mass = state.mass();
        if (!(mass > 0) || mass > cfg.grabMaxMass) return "Too heavy to grab";
        Vec3 eye = player.getEyePosition();
        double reach = Math.max(MIN_REACH, Math.min(MAX_REACH, eye.distanceTo(worldPoint)));
        if (eye.distanceTo(worldPoint) > player.blockInteractionRange() + 1.0) return "Too far away";
        stop(player);
        var hold = new Hold(player, id, state.toLocal(new Vector3d(worldPoint.x, worldPoint.y, worldPoint.z)), reach);
        aim(player, hold);
        hold.lifts = mass <= cfg.grabLiftMass * hold.strength;
        HOLDS.put(player.getUUID(), hold);
        body.pusher(PUSHER, (s, push) -> pull(hold, s, push));
        return null;
    }

    public static void stop(ServerPlayer player) {
        Hold hold = HOLDS.remove(player.getUUID());
        if (hold != null) release(hold);
    }

    /** Let go and push the body the way the player looks. Light bodies fly, heavy ones only shove. */
    public static void throwHeld(ServerPlayer player) {
        Hold hold = HOLDS.remove(player.getUUID());
        if (hold == null) return;
        release(hold);
        KhysBody body = KhysBody.of(hold.body);
        if (!alive(body)) return;
        KhysBodyState state = body.state();
        double mass = state.mass();
        double lift = Math.max(1e-3, KhysicsConfig.get().grabLiftMass * hold.strength);
        double speed = THROW_SPEED * Math.min(1.0, lift / mass);
        // a little lift on top of the look, like a thrown item, so a throw at your feet still carries
        Vec3 look = player.getLookAngle().add(0, 0.2, 0).normalize();
        Vector3d impulse = new Vector3d(look.x, look.y, look.z).mul(mass * speed);
        body.kickAt(impulse, state.toWorld(hold.anchor));
    }

    /** Put the held body into the inventory as its blocks. Returns why it was refused, or null. */
    public static String pocket(ServerPlayer player) {
        Hold hold = HOLDS.get(player.getUUID());
        if (hold == null) return "Hold something first";
        KontraEntry entry = KoperPhys.all().get(hold.body);
        if (entry == null) { stop(player); return "Nothing to pocket"; }
        if (!player.mayBuild()) return "Can't take blocks here";
        String why = pocketProblem(entry);
        if (why == null && !player.isCreative() && unbreakable(entry)) why = "Can't be broken, so it can't be pocketed";
        if (why != null) return why;
        HOLDS.remove(player.getUUID());
        release(hold);
        for (var state : entry.blocks.values()) {
            if (!givesItem(state)) continue;
            var item = state.getBlock().asItem();
            if (item == Items.AIR) continue;
            var stack = new ItemStack(item);
            if (!player.getInventory().add(stack)) com.koper.koper_lib.core.KoperWyrzucacz.drop(player, stack, false);
        }
        KoperPhys.destroyKontraktion(player.level().getServer(), hold.body);
        return null;
    }

    // a door, a tall plant and a bed are two blocks but one item
    static boolean givesItem(BlockState state) {
        if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
            && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) return false;
        return !state.hasProperty(BlockStateProperties.BED_PART) || state.getValue(BlockStateProperties.BED_PART) != BedPart.HEAD;
    }

    private static boolean unbreakable(KontraEntry entry) {
        for (var state : entry.blocks.values())
            if (state.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO) < 0) return true;
        return false;
    }

    /** Why a body cannot go into the inventory, or null when it can. */
    public static String pocketProblem(KontraEntry entry) {
        if (entry.blocks.isEmpty()) return "Nothing to pocket";
        if (!entry.blockEntities.isEmpty()) return "Has a block with contents, empty it into the world first";
        if (!entry.localData.isEmpty()) return "Has parts with their own data and can't be pocketed";
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (BlockPos p : entry.blocks.keySet()) {
            minX = Math.min(minX, p.getX()); maxX = Math.max(maxX, p.getX());
            minY = Math.min(minY, p.getY()); maxY = Math.max(maxY, p.getY());
            minZ = Math.min(minZ, p.getZ()); maxZ = Math.max(maxZ, p.getZ());
        }
        if (maxX - minX >= POCKET_SIZE || maxY - minY >= POCKET_SIZE || maxZ - minZ >= POCKET_SIZE)
            return "Too big to pocket, it has to fit in " + POCKET_SIZE + "x" + POCKET_SIZE + "x" + POCKET_SIZE;
        return null;
    }

    private static void tick(MinecraftServer server) {
        if (HOLDS.isEmpty()) return;
        var cfg = KhysicsConfig.get();
        for (var e : HOLDS.entrySet()) {
            Hold hold = e.getValue();
            ServerPlayer player = hold.player;
            String why = null;
            KhysBody body = KhysBody.of(hold.body);
            if (player.isRemoved() || !player.isAlive() || player.isSpectator() || player.isPassenger()) why = "";
            else if (!cfg.playerGrab) why = "Grabbing is off on this server";
            else if (!alive(body) || body.level() != player.level()) why = "";
            else {
                KhysBodyState state = body.state();
                if (state.mass() > cfg.grabMaxMass) why = "Too heavy to hold";
                else {
                    aim(player, hold);
                    hold.lifts = state.mass() <= cfg.grabLiftMass * hold.strength;
                    Vector3d point = state.toWorld(hold.anchor);
                    if (!hold.keep && point.distance(hold.tx, hold.ty, hold.tz) > BREAK_DISTANCE) why = "Lost the grip";
                }
            }
            if (why != null) {
                HOLDS.remove(e.getKey(), hold);
                release(hold);
                if (!why.isEmpty()) player.sendOverlayMessage(Component.literal(why));
            }
        }
    }

    private static void aim(ServerPlayer player, Hold hold) {
        Vec3 target = player.getEyePosition().add(player.getLookAngle().scale(hold.reach));
        hold.tx = target.x; hold.ty = target.y; hold.tz = target.z;
    }

    private static void release(Hold hold) {
        KhysBody body = KhysBody.of(hold.body);
        if (alive(body)) body.clearPusher(PUSHER);
    }

    // physics thread: spring the held point toward the hand, capped at a player's strength
    static void pull(Hold hold, KhysBodyState state, com.koper.koper_lib.physics.body.KhysPush push) {
        double mass = state.mass();
        if (!(mass > 0)) return;
        Vector3d point = state.toWorld(hold.anchor);
        Vector3d v = state.velocityAt(point);
        Vector3d g = state.gravity();
        Vector3d force = new Vector3d(hold.tx, hold.ty, hold.tz).sub(point).mul(STIFFNESS)
            .sub(v.mul(DAMPING)).mul(mass);
        // hold the body up against gravity, as far as the cap allows
        force.sub(new Vector3d(g).mul(mass));
        double lift = Math.max(1e-3, KhysicsConfig.get().grabLiftMass * hold.strength);
        double cap = 2.0 * lift * Math.max(1.0, g.length());
        double size = force.length();
        if (size > cap) force.mul(cap / size);
        push.forceAt(force, point);
        // a carried body stops tumbling in the hand; a dragged one keeps its own spin
        if (hold.lifts) push.angularAcceleration(state.omega().mul(-6.0));
    }
}
