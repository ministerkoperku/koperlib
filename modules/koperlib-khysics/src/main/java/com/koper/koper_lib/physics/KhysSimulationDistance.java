package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperPerWorld;
import com.koper.koper_lib.panama.KoperPhysBridge;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * kontraSimulationDistance: a machine nobody is near stands still and costs almost nothing, the way
 * chunks past the simulation distance do. A machine moves as one, so it stays awake as long as any of
 * its bodies is in range, and it keeps its motion for when somebody comes back.
 */
final class KhysSimulationDistance {
    private static final float WAKE_MARGIN = 16f;
    private static final Set<Long> FROZEN = KoperPerWorld.all(new HashSet<>());

    private KhysSimulationDistance() {}

    static boolean frozen(long body) { return FROZEN.contains(body); }

    static void tick(MinecraftServer server, long tickCounter) {
        if (tickCounter % 20 != 7) return;
        float limit = KhysicsConfig.get().kontraSimulationDistance;
        if (limit <= 0f) {
            if (!FROZEN.isEmpty()) thawAll();
            return;
        }
        FROZEN.removeIf(id -> !KoperPhys.all().containsKey(id));
        Set<Long> seen = new HashSet<>();
        for (var entry : KoperPhys.all().entrySet()) {
            long id = entry.getKey();
            if (!seen.add(id)) continue;
            List<Long> machine = KoperPhys.assemblyOf(id);
            seen.addAll(machine);
            ServerLevel level = KoperPhys.findLevel(server, entry.getValue().levelKey());
            if (level == null) continue;
            float nearest = Float.POSITIVE_INFINITY;
            for (long body : machine) nearest = Math.min(nearest, distanceToPlayers(level, body));
            boolean frozen = FROZEN.contains(id);
            if (!frozen && nearest > limit + WAKE_MARGIN) setFrozen(machine, true);
            else if (frozen && nearest < limit) setFrozen(machine, false);
        }
    }

    private static float distanceToPlayers(ServerLevel level, long body) {
        KontraEntry data = KoperPhys.all().get(body);
        float[] pos = KoperPhys.bodyPos(body);
        if (data == null || pos == null) return Float.POSITIVE_INFINITY;
        float best = Float.POSITIVE_INFINITY;
        for (ServerPlayer player : level.players()) {
            double dx = player.getX() - pos[0], dy = player.getY() - pos[1], dz = player.getZ() - pos[2];
            best = Math.min(best, (float)Math.sqrt(dx * dx + dy * dy + dz * dz) - data.cachedRadius);
        }
        return best;
    }

    private static void setFrozen(List<Long> machine, boolean frozen) {
        for (long body : machine) {
            KontraEntry data = KoperPhys.all().get(body);
            if (data == null) continue;
            KoperPhysBridge.setFrozen(data.worldHandle(), body, frozen);
            if (frozen) FROZEN.add(body); else FROZEN.remove(body);
        }
    }

    private static void thawAll() {
        for (long body : Set.copyOf(FROZEN)) {
            KontraEntry data = KoperPhys.all().get(body);
            if (data != null) KoperPhysBridge.setFrozen(data.worldHandle(), body, false);
        }
        FROZEN.clear();
    }
}
