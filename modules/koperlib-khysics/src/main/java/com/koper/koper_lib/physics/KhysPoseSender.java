package com.koper.koper_lib.physics;

import com.koper.koper_lib.network.KenderUpdatePayload;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Who gets which body's pose this tick. Every body used to go to every player in the level every
 * tick: resting ones, and ones a thousand blocks away. Now a player gets a body that is within its
 * view distance and either moved (any bit of its pose or flags changed), is due its once-a-second
 * keyframe, or just came into range. The client holds a skipped body still (KenderPlayback.History).
 * Server thread only.
 */
final class KhysPoseSender {
    static final int KEYFRAME_TICKS = 20;

    private record Sent(float[] transform, long tick) {}

    // what each body last went out as, and when
    private static final Long2ObjectOpenHashMap<Sent> LAST = new Long2ObjectOpenHashMap<>();
    // per player: the bodies that were in its range last tick, so one coming into range gets its pose
    private static final Map<UUID, LongOpenHashSet> IN_RANGE = new HashMap<>();
    private static long lastPrune;

    private KhysPoseSender() {}

    static void send(ServerLevel level, long tick, List<Long> ids, List<float[]> transforms) {
        int n = ids.size();
        boolean[] fresh = new boolean[n];
        for (int i = 0; i < n; i++) {
            long id = ids.get(i);
            float[] tf = transforms.get(i);
            Sent last = LAST.get(id);
            if (last == null || tick - last.tick() >= KEYFRAME_TICKS || !Arrays.equals(last.transform(), tf)) {
                fresh[i] = true;
                LAST.put(id, new Sent(tf, tick));
            }
        }
        double reach = (level.getServer().getPlayerList().getViewDistance() + 1) * 16.0;
        var all = KoperPhys.all();
        for (ServerPlayer player : level.players()) {
            LongOpenHashSet before = IN_RANGE.get(player.getUUID());
            LongOpenHashSet now = new LongOpenHashSet();
            List<Long> outIds = new ArrayList<>();
            List<float[]> outTfs = new ArrayList<>();
            double px = player.getX(), pz = player.getZ();
            for (int i = 0; i < n; i++) {
                long id = ids.get(i);
                float[] tf = transforms.get(i);
                var entry = all.get(id);
                double r = reach + (entry != null ? entry.cachedRadius : 0f);
                double dx = tf[0] - px, dz = tf[2] - pz;
                if (dx * dx + dz * dz > r * r) continue;
                now.add(id);
                if (fresh[i] || before == null || !before.contains(id)) {
                    outIds.add(id);
                    outTfs.add(tf);
                }
            }
            IN_RANGE.put(player.getUUID(), now);
            // nothing near it at all: nothing to say. bodies near but resting: an empty packet still
            // walks the client's clock, so the next one to move doesn't arrive like a lag spike
            if (now.isEmpty()) continue;
            long[] idArr = new long[outIds.size()];
            for (int i = 0; i < idArr.length; i++) idArr[i] = outIds.get(i);
            com.koper.koper_lib.network.KoperNetworking.sendToPlayer(player, new KenderUpdatePayload(tick, idArr, outTfs.toArray(new float[0][])));
        }
        if (tick - lastPrune >= 200) prune(level, tick);
    }

    // bodies that are gone and players that left, now and then
    private static void prune(ServerLevel level, long tick) {
        lastPrune = tick;
        var all = KoperPhys.all();
        LAST.keySet().removeIf(id -> !all.containsKey(id));
        var online = new java.util.HashSet<UUID>();
        for (ServerPlayer p : level.getServer().getPlayerList().getPlayers()) online.add(p.getUUID());
        IN_RANGE.keySet().retainAll(online);
    }

    static void clear() {
        LAST.clear();
        IN_RANGE.clear();
        lastPrune = 0;
    }
}
