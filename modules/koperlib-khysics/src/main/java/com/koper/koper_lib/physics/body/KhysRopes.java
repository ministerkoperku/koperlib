package com.koper.koper_lib.physics.body;

import com.koper.koper_lib.api.core.KoperPerWorld;
import com.koper.koper_lib.physics.KoperPhys;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.level.ServerPlayer;
import org.joml.Vector3d;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

// players on ropes, server side. climbing and riding a rope are moved by the client (KhysRopeMoves);
// here a player whose body touches a rope takes no fall damage and is not kicked for floating
public final class KhysRopes {
    private KhysRopes() {}

    // how close the rope must pass the player's body, feet to a bit over the head
    static final double TOUCH = 1.0;
    private static final Set<UUID> ON_ROPE = KoperPerWorld.all(ConcurrentHashMap.newKeySet());
    private static boolean initialized;

    public static synchronized void init() {
        if (initialized) return;
        initialized = true;
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            ON_ROPE.clear();
            if (KhysTethers.all().isEmpty()) return;
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (touching(player) == null) continue;
                ON_ROPE.add(player.getUUID());
                player.resetFallDistance();
            }
        });
    }

    /** true while the player hangs on, climbs or rides a rope */
    public static boolean onRope(ServerPlayer player) {
        return ON_ROPE.contains(player.getUUID());
    }

    /** the rope the player's body touches, or null */
    public static KhysTethers.Tether touching(ServerPlayer player) {
        String level = KoperPhys.levelKey(player.level());
        Vector3d feet = new Vector3d(player.getX(), player.getY(), player.getZ());
        Vector3d top = new Vector3d(player.getX(), player.getY() + player.getBbHeight() + 0.4, player.getZ());
        for (var tether : KhysTethers.all()) {
            if (!level.equals(KhysTethers.levelOf(tether))) continue;
            Vector3d[] points = KhysRopeShape.shape(player.level(), tether);
            if (points == null) continue;
            for (int i = 0; i + 1 < points.length; i++)
                if (segmentsDistance(feet, top, points[i], points[i + 1]) < TOUCH) return tether;
        }
        return null;
    }

    /** the rope the player looks at within reach, or null */
    public static KhysTethers.Tether aimed(ServerPlayer player, double reach) {
        String level = KoperPhys.levelKey(player.level());
        var eyePos = player.getEyePosition();
        var lookVec = player.getLookAngle();
        Vector3d eye = new Vector3d(eyePos.x, eyePos.y, eyePos.z), look = new Vector3d(lookVec.x, lookVec.y, lookVec.z).normalize();
        KhysTethers.Tether best = null;
        double bestOff = Double.MAX_VALUE;
        for (var tether : KhysTethers.all()) {
            if (!level.equals(KhysTethers.levelOf(tether))) continue;
            Vector3d[] points = KhysRopeShape.shape(player.level(), tether);
            if (points == null) continue;
            var spot = KhysRopeShape.aimed(points, eye, look, reach, AIM);
            if (spot != null && spot.distance() < bestOff) { best = tether; bestOff = spot.distance(); }
        }
        return best;
    }

    // how far a rope can be reached to ride it
    public static final double REACH = 4.0;
    // a rope counts as aimed at when the crosshair passes this close to it
    public static final double AIM = 0.6;

    // closest distance between segments p1..p2 and q1..q2, by sampling the second (ropes are short pieces)
    static double segmentsDistance(Vector3d p1, Vector3d p2, Vector3d q1, Vector3d q2) {
        double best = Double.MAX_VALUE;
        for (int k = 0; k <= 8; k++) {
            Vector3d q = new Vector3d(q1).lerp(q2, k / 8.0);
            best = Math.min(best, KhysRopeShape.segmentDistance(p1, p2, q));
        }
        return best;
    }
}
