package com.koper.koper_lib.physics.body;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

// the player on a rope, client side (the client moves its own player; KhysRopes on the server only
// keeps it from fall damage and the floating kick).
//
// climbing: walk into a steep rope (over about 37 degrees) and you hang on it. jump or forward climbs,
// sneak holds still, nothing slides you slowly down. no item needed.
//
// riding (a zipline): startRide on a rope you look at, an addon's item calls it. you hang under the rope
// and slide along it by its slope, gravity pulling you downhill and the air slowing you; at an end you
// stop and hang. jump lets go with a hop, sneak just lets go. works on a rope tied to a moving ship too
public final class KhysRopeMoves {
    private KhysRopeMoves() {}

    static final double GRAVITY = 24, DRAG = 0.5, MAX_SPEED = 18, HANG = 2.3, END = 0.4;
    // a piece steeper than this (sine of its slope) is climbed rather than walked past
    static final double STEEP = 0.6;
    static final double REACH = KhysRopes.REACH;

    private static String riding;
    private static double along, speed;
    private static boolean jumpWasDown, climbing;

    public static void init() {
        KhysRopeShape.holder = entity -> (climbing || riding != null) && entity == Minecraft.getInstance().player;
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            LocalPlayer player = mc.player;
            if (player == null || mc.level == null) { riding = null; return; }
            boolean jump = mc.options.keyJump.isDown();
            climbing = false;
            try {
                if (riding != null) ride(mc, player, jump);
                else climb(mc, player, jump);
            } finally {
                jumpWasDown = jump;
            }
        });
    }

    public static boolean riding() { return riding != null; }

    /** the rope the player looks at within reach, by id, or null */
    public static String aimed(LocalPlayer player) {
        Vec3 e = player.getEyePosition(), l = player.getLookAngle();
        Vector3d eye = new Vector3d(e.x, e.y, e.z), look = new Vector3d(l.x, l.y, l.z).normalize();
        String best = null;
        double bestOff = Double.MAX_VALUE;
        for (var entry : KhysTethersClient.shapes().entrySet()) {
            var spot = KhysRopeShape.aimed(entry.getValue(), eye, look, REACH, KhysRopes.AIM);
            if (spot != null && spot.distance() < bestOff) { best = entry.getKey(); bestOff = spot.distance(); }
        }
        return best;
    }

    /** hangs the player under the rope they look at and lets them slide; false when there is none */
    public static boolean startRide(LocalPlayer player) {
        String id = aimed(player);
        if (id == null) return false;
        Vector3d[] points = KhysTethersClient.shapes().get(id);
        if (points == null) return false;
        Vec3 e = player.getEyePosition();
        var spot = KhysRopeShape.nearest(points, new Vector3d(e.x, e.y, e.z));
        riding = id;
        along = spot.along();
        // keep what the player already had along the rope
        Vector3d tangent = KhysRopeShape.tangent(points, along);
        Vec3 v = player.getDeltaMovement();
        speed = (v.x * tangent.x + v.y * tangent.y + v.z * tangent.z) * 20;
        jumpWasDown = true;
        return true;
    }

    public static void stopRide() { riding = null; }

    private static void ride(Minecraft mc, LocalPlayer player, boolean jump) {
        Vector3d[] points = KhysTethersClient.shapes().get(riding);
        if (points == null || player.isPassenger() || !player.isAlive() || player.getAbilities().flying) { riding = null; return; }
        double length = KhysRopeShape.length(points);
        Vector3d tangent = KhysRopeShape.tangent(points, along);
        if (jump && !jumpWasDown || mc.options.keyShift.isDown()) {
            riding = null;
            player.setDeltaMovement(tangent.x * speed / 20, tangent.y * speed / 20 + (jump ? 0.42 : 0), tangent.z * speed / 20);
            return;
        }
        double dt = 0.05;
        speed += (-GRAVITY * tangent.y - DRAG * speed) * dt;
        speed = Math.max(-MAX_SPEED, Math.min(MAX_SPEED, speed));
        along += speed * dt;
        if (along < END) { along = END; speed = 0; }
        if (along > length - END) { along = Math.max(END, length - END); speed = 0; }
        Vector3d hold = KhysRopeShape.at(points, along).sub(0, HANG, 0);
        player.setDeltaMovement(hold.x - player.getX(), hold.y - player.getY(), hold.z - player.getZ());
        player.resetFallDistance();
    }

    private static void climb(Minecraft mc, LocalPlayer player, boolean jump) {
        if (player.getAbilities().flying || player.isPassenger()) return;
        Vector3d feet = new Vector3d(player.getX(), player.getY(), player.getZ());
        Vector3d head = new Vector3d(player.getX(), player.getY() + player.getBbHeight(), player.getZ());
        Vector3d chest = new Vector3d(player.getX(), player.getY() + player.getBbHeight() * 0.6, player.getZ());
        Vector3d grip = null;
        for (Vector3d[] points : KhysTethersClient.shapes().values()) {
            for (int i = 0; i + 1 < points.length; i++) {
                Vector3d a = points[i], b = points[i + 1];
                double len = a.distance(b);
                if (len < 1e-6 || Math.abs(b.y - a.y) / len < STEEP) continue;
                if (KhysRopes.segmentsDistance(feet, head, a, b) > 0.55) continue;
                grip = KhysRopeShape.nearest(new Vector3d[]{a, b}, chest).point();
                break;
            }
            if (grip != null) break;
        }
        if (grip == null) return;
        climbing = true;
        Vec3 v = player.getDeltaMovement();
        double vy;
        // the player moves by this next tick before gravity touches it: 4 b/s up, still, or a slow slide
        if (jump || mc.options.keyUp.isDown()) vy = 0.2;
        else if (mc.options.keyShift.isDown()) vy = 0;
        else vy = -0.04;
        player.setDeltaMovement(v.x * 0.5 + (grip.x - chest.x) * 0.15, vy, v.z * 0.5 + (grip.z - chest.z) * 0.15);
        player.resetFallDistance();
    }
}
