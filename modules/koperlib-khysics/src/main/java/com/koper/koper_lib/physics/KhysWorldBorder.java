package com.koper.koper_lib.physics;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.border.WorldBorder;

import java.util.HashMap;
import java.util.Map;

// the world border stops physics builds the way it stops players. without this a plane flew past
// ±5000, the pilot died to border damage and the plane stayed out of reach (performance-eaters doc).
// a build whose hull would cross the border loses the part of its velocity that points out; one
// that is already out (border shrank, teleported, spawned there) is pushed back in slowly
final class KhysWorldBorder {
    private KhysWorldBorder() {}

    // m/s back toward the inside for a build that is already past the border
    private static final float PUSH_IN = 2f;
    // ticks a second: getKontraVelocity is a per-tick delta, setBodyVelocity takes m/s
    private static final float TPS = 20f;

    // body id -> {block count when measured, hull radius}; measuring walks every block offset
    private static final Map<Long, float[]> RADIUS = new HashMap<>();

    static void clear() {
        RADIUS.clear();
    }

    static void tick(MinecraftServer server) {
        if (!KhysicsConfig.get().worldBorder) return;
        if (server.getTickCount() % 200 == 0) RADIUS.keySet().retainAll(KoperPhys.all().keySet());
        for (var e : KoperPhys.all().entrySet()) {
            ServerLevel level = KoperPhys.levelFor(e.getValue());
            if (level == null) continue;
            long id = e.getKey();
            float[] pos = KoperPhys.getCachedPos(id);
            if (pos == null) continue;
            WorldBorder border = level.getWorldBorder();
            float r = radius(id, e.getValue());
            // cheap reject: nearly every build is far from the border
            if (border.getDistanceToBorder(pos[0], pos[2]) > r + 8) continue;
            float[] step = KoperPhys.getKontraVelocity(id);
            if (step == null) continue;
            float vx = step[0] * TPS, vy = step[1] * TPS, vz = step[2] * TPS;
            float nx = clamp(vx, pos[0], r, border.getMinX(), border.getMaxX());
            float nz = clamp(vz, pos[2], r, border.getMinZ(), border.getMaxZ());
            if (nx != vx || nz != vz) KoperPhys.setBodyVelocity(id, nx, vy, nz);
        }
    }

    // one axis: drop outward speed once the hull reaches the border, push in when the centre is out
    private static float clamp(float v, float at, float r, double min, double max) {
        if (at > max) return Math.min(v, -PUSH_IN);
        if (at < min) return Math.max(v, PUSH_IN);
        if (at + r >= max && v > 0) return 0f;
        if (at - r <= min && v < 0) return 0f;
        return v;
    }

    private static float radius(long id, KontraEntry entry) {
        int blocks = entry.blockOffsets.size();
        float[] cached = RADIUS.get(id);
        if (cached != null && cached[0] == blocks) return cached[1];
        double far = 0;
        for (float[] o : entry.blockOffsets.values()) far = Math.max(far, o[0] * o[0] + o[1] * o[1] + o[2] * o[2]);
        float r = (float) Math.sqrt(far) + 0.5f;
        RADIUS.put(id, new float[]{blocks, r});
        return r;
    }
}
