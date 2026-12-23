package com.koper.koper_lib.kender;

import com.koper.koper_lib.physics.KontraGlue;
import com.koper.koper_lib.physics.KontraSeat;
import com.koper.koper_lib.physics.scope.KhysScope;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.CameraType;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

// third person that orbits the whole machine the player is on instead of the player.
// the player still steers and walks as usual, only the camera pivot moves to the body's centre
@Environment(EnvType.CLIENT)
public final class KontraMachineCamera {

    private static final KeyMapping KEY = new KeyMapping(
            "key.koper_lib.kontra_machine_camera",
            InputConstants.Type.KEYBOARD,
            InputConstants.KEY_J,
            KontraRideClient.KOPER_KEYS);
    // stepping off a deck for a jump must not snap the camera back to the player
    private static final double KEEP_MARGIN = 6.0;

    private static boolean on;
    private static CameraType before;
    private static long bodyId;

    private KontraMachineCamera() {}

    public static KeyMapping key() {
        return KEY;
    }

    public static boolean active() {
        return on;
    }

    // owner 2026-11-15: only while seated on a physics body, J turns it on and off by hand, and getting
    // up puts the camera back to whatever it was before
    static void tick(Minecraft mc) {
        long seated = mc.player == null ? 0L : seatedBody(mc.player);
        while (KEY.consumeClick()) {
            if (!on && seated == 0L) {
                if (mc.player != null)
                    mc.gui.hud.setOverlayMessage(Component.literal("Machine camera: sit on a machine first"), false);
                continue;
            }
            setOn(mc, !on);
        }
        if (on && seated == 0L) setOn(mc, false);
        if (!on || mc.player == null) {
            bodyId = 0L;
            return;
        }
        bodyId = pick(mc.player);
    }

    private static void setOn(Minecraft mc, boolean value) {
        on = value;
        if (on) {
            before = mc.options.getCameraType();
            if (before.isFirstPerson()) mc.options.setCameraType(CameraType.THIRD_PERSON_BACK);
        } else if (before != null) {
            mc.options.setCameraType(before);
            before = null;
        }
        if (mc.player != null)
            mc.gui.hud.setOverlayMessage(Component.literal("Machine camera: " + (on ? "on" : "off")), false);
    }

    // a koperlib seat on a live body, or any other seat (a mod's chair) riding inside a body's bounds
    private static long seatedBody(LocalPlayer player) {
        Entity vehicle = player.getVehicle();
        if (vehicle == null) return 0L;
        if (vehicle instanceof KontraSeat seat)
            return KenderClientState.getById(seat.kontraId()) != null ? seat.kontraId() : 0L;
        long now = System.nanoTime();
        for (KenderClientState.KontraRenderData k : KenderClientState.all())
            if (near(k, vehicle.position(), now, 1.0)) return k.id;
        return 0L;
    }

    static void clear() {
        bodyId = 0L;
    }

    // the seat's body, then the deck under the feet, then the last body while still close to it,
    // then any body the player stands inside the bounds of
    private static long pick(LocalPlayer player) {
        if (player.getVehicle() instanceof KontraSeat seat && KenderClientState.getById(seat.kontraId()) != null)
            return seat.kontraId();
        long deck = KontraGlue.mind(player).deckId;
        if (deck != 0L && KenderClientState.getById(deck) != null) return deck;
        long now = System.nanoTime();
        KenderClientState.KontraRenderData last = KenderClientState.getById(bodyId);
        if (last != null && near(last, player.position(), now, KEEP_MARGIN)) return bodyId;
        for (KenderClientState.KontraRenderData k : KenderClientState.all())
            if (near(k, player.position(), now, 1.5)) return k.id;
        return 0L;
    }

    private static boolean near(KenderClientState.KontraRenderData k, Vec3 at, long now, double margin) {
        double[] frame = frame(k, now);
        if (frame == null) return false;
        double reach = frame[3] + margin;
        return at.distanceToSqr(frame[0], frame[1], frame[2]) <= reach * reach;
    }

    /** Where the camera goes this frame, or null to leave vanilla's third person alone. */
    public static Vec3 position(Entity viewer, Level level, Vec3 forwards) {
        if (!on || bodyId == 0L || viewer != Minecraft.getInstance().player) return null;
        KenderClientState.KontraRenderData k = KenderClientState.getById(bodyId);
        double[] frame = k == null ? null : frame(k, System.nanoTime());
        if (frame == null) return null;
        Vec3 centre = new Vec3(frame[0], frame[1], frame[2]);
        double distance = Math.max(6.0, Math.min(96.0, frame[3] * 1.6 + 4.0));
        Vec3 to = centre.subtract(forwards.scale(distance));
        // terrain only: a clip against kontras would hit the machine we are looking at from inside
        var bypass = KhysScope.CLIENT_BLOCK_LOOKUP_BYPASS.enter();
        try {
            var hit = level.clip(new ClipContext(centre, to, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, viewer));
            if (hit.getType() != HitResult.Type.MISS) {
                double clipped = hit.getLocation().distanceTo(centre) - 0.3;
                // terrain closer than the hull itself would park the camera inside the machine; let it through
                if (clipped > frame[3]) return centre.subtract(forwards.scale(clipped));
            }
        } finally {
            bypass.close();
        }
        return to;
    }

    // world centre of the body's block bounds and their half diagonal, on the same clock kender draws it
    private static double[] frame(KenderClientState.KontraRenderData k, long now) {
        float[] p = KenderClientState.renderPos(k, now);
        float[] q = KenderClientState.renderRot(k, now);
        float[] o = k.offsets;
        if (p == null || q == null || o == null || o.length < 3) return null;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (int i = 0; i + 2 < o.length; i += 3) {
            minX = Math.min(minX, o[i]); maxX = Math.max(maxX, o[i]);
            minY = Math.min(minY, o[i + 1]); maxY = Math.max(maxY, o[i + 1]);
            minZ = Math.min(minZ, o[i + 2]); maxZ = Math.max(maxZ, o[i + 2]);
        }
        double cx = (minX + maxX) * 0.5, cy = (minY + maxY) * 0.5, cz = (minZ + maxZ) * 0.5;
        double hx = (maxX - minX) * 0.5 + 0.5, hy = (maxY - minY) * 0.5 + 0.5, hz = (maxZ - minZ) * 0.5 + 0.5;
        // q is x, y, z, w
        double tx = 2.0 * (q[1] * cz - q[2] * cy);
        double ty = 2.0 * (q[2] * cx - q[0] * cz);
        double tz = 2.0 * (q[0] * cy - q[1] * cx);
        return new double[] {
            p[0] + cx + q[3] * tx + q[1] * tz - q[2] * ty,
            p[1] + cy + q[3] * ty + q[2] * tx - q[0] * tz,
            p[2] + cz + q[3] * tz + q[0] * ty - q[1] * tx,
            Math.sqrt(hx * hx + hy * hy + hz * hz)
        };
    }
}
