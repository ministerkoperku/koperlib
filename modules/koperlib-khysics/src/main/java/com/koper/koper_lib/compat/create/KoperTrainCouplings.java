package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.api.core.KoperNetwork;
import com.koper.koper_lib.network.KontraTrainCouplingsPayload;
import com.koper.koper_lib.network.KontraTrainCouplingsPayload.Link;
import com.koper.koper_lib.panama.KoperPhysBridge;
import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.body.KhysBodyState;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class KoperTrainCouplings {
    private record Joint(long world, long id, Link link) {}
    private record Couplings(ServerLevel level, List<Link> links, List<Joint> joints, boolean wreck) {}
    private static final Map<UUID, Couplings> TRAINS = new HashMap<>();

    private KoperTrainCouplings() {}

    static void init() {
        KoperNetwork.onJoin("khysics", "train-couplings", (player, server) -> send(player));
    }

    static void clear() { TRAINS.clear(); }

    static void send(ServerPlayer player) {
        TRAINS.forEach((id, set) -> {
            if (player.level() == set.level)
                KoperNetwork.send(player, new KontraTrainCouplingsPayload(id, set.level.dimension().identifier().toString(), set.links));
        });
    }

    static boolean current(UUID train, int links, boolean wreck) {
        Couplings set = TRAINS.get(train);
        return set != null && set.links.size() == links && set.wreck == wreck;
    }

    static void replace(UUID train, ServerLevel level, List<Link> links, boolean wreck) {
        destroy(TRAINS.remove(train));
        if (!links.isEmpty()) {
            List<Joint> joints = wreck ? links.stream().map(KoperTrainCouplings::attach).toList() : List.of();
            TRAINS.put(train, new Couplings(level, links, joints, wreck));
        }
        KoperNetwork.broadcast(level, new KontraTrainCouplingsPayload(train, level.dimension().identifier().toString(), links));
    }

    static void remove(UUID train) {
        Couplings set = TRAINS.remove(train);
        if (set == null) return;
        destroy(set);
        KoperNetwork.broadcast(set.level, new KontraTrainCouplingsPayload(train, set.level.dimension().identifier().toString(), List.of()));
    }

    private static void destroy(Couplings set) {
        if (set == null) return;
        for (Joint joint : set.joints)
            if (joint.id > 0) KoperPhysBridge.destroyJoint(joint.world, joint.id);
    }

    private static Joint attach(Link link) {
        var first = KoperPhys.all().get(link.first());
        var second = KoperPhys.all().get(link.second());
        if (first == null || second == null || first.worldHandle() != second.worldHandle())
            return new Joint(0, -1, link);
        long world = first.worldHandle();
        long id = KoperPhysBridge.createRopeJoint(world, link.first(), link.second(),
            localOffset(first.grid(link.first()), link.anchorFirst()),
            localOffset(second.grid(link.second()), link.anchorSecond()), link.length());
        return new Joint(world, id, link);
    }

    private static float[] localOffset(KontraGrid grid, Vec3 anchor) {
        var base = grid.toGrid(net.minecraft.core.BlockPos.ZERO);
        return grid.offsetForBoundGridPoint(base.getX() + anchor.x, base.getY() + anchor.y, base.getZ() + anchor.z);
    }

    private static Vector3d vector(float[] value) {
        return new Vector3d(value[0], value[1], value[2]);
    }

    // Backends without a native rope still apply a tension impulse at both mounts.
    static void tick(UUID train) {
        Couplings set = TRAINS.get(train);
        if (set == null) return;
        for (Joint joint : set.joints) {
            if (joint.id > 0 || joint.world == 0) continue;
            Link link = joint.link;
            var a = KoperPhys.all().get(link.first());
            var b = KoperPhys.all().get(link.second());
            if (a == null || b == null) continue;
            float[] rawA = KoperPhysBridge.bodyState(joint.world, link.first());
            float[] rawB = KoperPhysBridge.bodyState(joint.world, link.second());
            if (rawA == null || rawB == null) continue;
            var stateA = new KhysBodyState(link.first(), rawA);
            var stateB = new KhysBodyState(link.second(), rawB);
            if (stateA.parked() || stateB.parked() || stateA.mass() <= 0 || stateB.mass() <= 0) continue;
            Vector3d atA = stateA.toWorld(vector(localOffset(a.grid(link.first()), link.anchorFirst())));
            Vector3d atB = stateB.toWorld(vector(localOffset(b.grid(link.second()), link.anchorSecond())));
            Vector3d axis = new Vector3d(atB).sub(atA);
            double distance = axis.length();
            double stretch = distance - link.length();
            if (stretch <= 0) continue;
            axis.div(distance);
            double separating = stateB.velocityAt(atB).sub(stateA.velocityAt(atA)).dot(axis);
            double correction = Math.clamp(separating * .7 + stretch * 4, 0, 8);
            axis.mul(correction / (1 / stateA.mass() + 1 / stateB.mass()));
            KoperPhys.applyImpulseAtPoint(link.first(), (float) axis.x, (float) axis.y, (float) axis.z,
                (float) atA.x, (float) atA.y, (float) atA.z);
            KoperPhys.applyImpulseAtPoint(link.second(), (float) -axis.x, (float) -axis.y, (float) -axis.z,
                (float) atB.x, (float) atB.y, (float) atB.z);
        }
    }
}
