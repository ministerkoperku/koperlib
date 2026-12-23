package com.koper.koper_lib.physics;

import com.koper.koper_lib.network.KontraStandersPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

// everything a body carries, sent every tick as (body, position in the body's frame). clients place
// those entities on the body as they draw it and ignore vanilla's world-space position for them, so
// hitbox, model and picking are one value. a release goes out as body 0, the client then goes back
// to vanilla's position for that entity.
public final class KontraStanders {
    private static final Map<Entity, Boolean> CARRIED = new IdentityHashMap<>();
    private static final Map<ServerLevel, List<Integer>> RELEASED = new HashMap<>();

    private KontraStanders() {}

    static void track(Entity entity) {
        if (!entity.level().isClientSide()) CARRIED.put(entity, Boolean.TRUE);
    }

    static void released(Entity entity) {
        if (entity.level().isClientSide() || CARRIED.remove(entity) == null) return;
        if (entity.level() instanceof ServerLevel level)
            RELEASED.computeIfAbsent(level, k -> new ArrayList<>()).add(entity.getId());
    }

    public static void tick(MinecraftServer server) {
        if (CARRIED.isEmpty() && RELEASED.isEmpty()) return;
        Map<ServerLevel, Map<Long, List<Object[]>>> byLevel = new HashMap<>();
        var it = CARRIED.keySet().iterator();
        while (it.hasNext()) {
            Entity e = it.next();
            long deck = KontraGlue.mind(e).deckId;
            if (e.isRemoved() || deck == 0L || !(e.level() instanceof ServerLevel level)) { it.remove(); continue; }
            Vec3 local = localOf(e, deck);
            if (local == null) continue;
            byLevel.computeIfAbsent(level, k -> new HashMap<>())
                .computeIfAbsent(deck, k -> new ArrayList<>()).add(new Object[]{e.getId(), local});
        }
        for (var lv : byLevel.entrySet()) {
            for (var d : lv.getValue().entrySet()) {
                var stands = d.getValue();
                int[] ids = new int[stands.size()];
                float[] locals = new float[stands.size() * 3];
                for (int i = 0; i < stands.size(); i++) {
                    ids[i] = (Integer) stands.get(i)[0];
                    Vec3 l = (Vec3) stands.get(i)[1];
                    locals[i * 3] = (float) l.x; locals[i * 3 + 1] = (float) l.y; locals[i * 3 + 2] = (float) l.z;
                }
                com.koper.koper_lib.network.KoperNetworking.broadcastToLevel(lv.getKey(), new KontraStandersPayload(d.getKey(), ids, locals));
            }
        }
        for (var r : RELEASED.entrySet()) {
            int[] ids = r.getValue().stream().mapToInt(Integer::intValue).toArray();
            com.koper.koper_lib.network.KoperNetworking.broadcastToLevel(r.getKey(), new KontraStandersPayload(0L, ids, new float[ids.length * 3]));
        }
        RELEASED.clear();
    }

    // the entity's spot in the frame it was carried with this tick. the body has usually stepped again
    // since, and its newest pose would put a fast rider a whole tick of travel off its spot
    private static Vec3 localOf(Entity e, long deck) {
        var m = KontraGlue.mind(e);
        KontraFrame frame;
        if (e instanceof ServerPlayer p) {
            // players are moved by their client, never by the server glue, so their base pose is stale
            Vec3 anchor = com.koper.koper_lib.network.KontraMotionServer.anchor(p, deck);
            if (anchor != null) return anchor;
            frame = com.koper.koper_lib.network.KontraMotionServer.frame(deck);
            if (frame == null) return null;
        } else if (m.basePos != null && m.baseRot != null) {
            frame = new KontraFrame(new Vec3(m.basePos[0], m.basePos[1], m.basePos[2]),
                new org.joml.Quaterniond(m.baseRot[0], m.baseRot[1], m.baseRot[2], m.baseRot[3]), Vec3.ZERO, Vec3.ZERO, Vec3.ZERO, 0);
        } else {
            frame = com.koper.koper_lib.network.KontraMotionServer.frame(deck);
            if (frame == null) return null;
        }
        Vec3 local = frame.toLocal(e.position());
        return KontraFrame.finite(local) ? local : null;
    }

    public static void clear() { CARRIED.clear(); RELEASED.clear(); }
}
