package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperRec;
import com.koper.koper_lib.network.KontraMotionServer;
import com.koper.koper_lib.panama.KoperPhysBridge;
import com.koper.koper_lib.physics.body.KhysBodyState;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;
import java.util.Comparator;

/** What a KoperRec recording knows about physics without anyone asking: the bodies, and where the players are. */
public final class KhysRecProbes {
    private static boolean wasOn;
    private static int tick;

    private KhysRecProbes() {}

    public static void serverTick(MinecraftServer server) {
        boolean on = KoperRec.on();
        if (on && !wasOn) bodies("start");
        wasOn = on;
        if (!on || ++tick % 4 != 0) return;
        for (var player : server.getPlayerList().getPlayers()) {
            var level = (ServerLevel) player.level();
            KoperRec.log("server-state", () -> {
                var eye = player.getEyePosition();
                var hull = KhysDryHull.hitAt(level, eye.x, eye.y, eye.z);
                return playerState(player) + " motion=" + KontraMotionServer.managed(player)
                    + " eyeHull=" + (hull == null ? "none" : hull.book().body + ":" + hull.pocket()
                        + " dry=" + hull.dry() + " flood=" + hull.book().flood());
            });
            var dimension = KoperPhys.levelKey(level);
            var at = player.position();
            long ridden = player.getVehicle() instanceof KontraSeat seat ? seat.kontraId() : KontraGlue.mind(player).deckId;
            if (ridden != 0) bodyPose(ridden);
            KoperPhys.all().entrySet().stream()
                .filter(e -> dimension.equals(e.getValue().levelKey()))
                .map(e -> e.getKey())
                .filter(id -> id != ridden && KoperPhys.getCachedPos(id) != null)
                .sorted(Comparator.comparingDouble(id -> distanceSquared(at, KoperPhys.getCachedPos(id))))
                .limit(4)
                .forEach(KhysRecProbes::bodyPose);
        }
    }

    public static String playerState(Player player) {
        var vehicle = player.getVehicle();
        var mind = KontraGlue.mind(player);
        String ride = vehicle instanceof KontraSeat seat ? "seat:" + seat.kontraId()
            : vehicle == null ? "none" : BuiltInRegistries.ENTITY_TYPE.getKey(vehicle.getType()).toString();
        return "tick=" + player.level().getGameTime() + " player=" + player.getScoreboardName()
            + " pos=" + player.position() + " velocity=" + player.getDeltaMovement()
            + " look=" + player.getYRot() + "," + player.getXRot()
            + " pose=" + player.getPose() + " ride=" + ride + " deck=" + mind.deckId
            + " parked=" + mind.parkedId + " ground=" + player.onGround()
            + " wet=" + player.isInWater() + " eyesWet=" + player.isUnderWater()
            + " swimming=" + player.isSwimming() + " ragdoll=" + KontraRagdoll.isRagdolled(player)
            + " air=" + player.getAirSupply();
    }

    private static double distanceSquared(Vec3 at, float[] pos) {
        return at.distanceToSqr(pos[0], pos[1], pos[2]);
    }

    private static void bodyPose(long id) {
        KoperRec.log("body-pose", () -> {
            var frame = KontraMotionServer.frame(id);
            var entry = KoperPhys.all().get(id);
            var snapshot = entry == null ? null : KoperPhysBridge.bodyState(entry.worldHandle(), id);
            String pose = "body=" + id + " pos=" + Arrays.toString(KoperPhys.getCachedPos(id))
                + " rot=" + Arrays.toString(KoperPhys.getCachedRot(id));
            if (frame == null || snapshot == null) return pose + " nativeState=unavailable";
            var state = new KhysBodyState(id, snapshot);
            var localCom = state.localCenterOfMass();
            return pose + " velocity=" + state.velocity() + " spin=" + state.omega()
                + " com=" + frame.toWorld(new Vec3(localCom.x, localCom.y, localCom.z));
        });
    }

    /** Every body: id, size, pose, and how many of its cells carry local data. */
    public static void bodies(String why) {
        KoperRec.log("bodies", () -> why + ": " + KoperPhys.all().size() + " bodies");
        for (var e : KoperPhys.all().entrySet()) {
            long id = e.getKey();
            var entry = e.getValue();
            KoperRec.log("body", () -> id + " " + entry.levelKey() + " blocks=" + entry.blocks.size()
                + " pos=" + Arrays.toString(KoperPhys.getCachedPos(id)) + " rot=" + Arrays.toString(KoperPhys.getCachedRot(id))
                + " localData=" + entry.localData.size() + " anchor=" + entry.grid(id).anchor());
        }
    }
}
