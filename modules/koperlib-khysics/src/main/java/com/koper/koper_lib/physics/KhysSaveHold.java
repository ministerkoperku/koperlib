package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperPerWorld;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.HashMap;
import java.util.Map;

// blocks that go into a body or come back out live in two files: the chunk and the body file. vanilla writes
// a changed chunk by itself within seconds, the bodies only on a full save minutes later, so a server that
// died in between brought the machine back twice (chest and all) or not at all. a chunk such a move touched
// now waits for the save that writes the bodies too. server thread only
public final class KhysSaveHold {
    private static final Map<String, LongOpenHashSet> HELD = KoperPerWorld.map(new HashMap<>());
    private static MinecraftServer due;

    private KhysSaveHold() {}

    /** The block here moved between the world and a body, or something else that is saved with the bodies. */
    public static void moved(ServerLevel level, BlockPos pos) {
        if (!level.getServer().isSameThread()) return;
        HELD.computeIfAbsent(KoperPhys.levelKey(level), key -> new LongOpenHashSet())
            .add(net.minecraft.world.level.ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4));
    }

    public static boolean held(ServerLevel level, long chunk) {
        if (HELD.isEmpty()) return false;
        var chunks = HELD.get(KoperPhys.levelKey(level));
        return chunks != null && chunks.contains(chunk);
    }

    // it cannot wait any longer (it unloads): then the bodies are written this tick as well
    public static void written(ServerLevel level, long chunk) {
        if (held(level, chunk)) due = level.getServer();
    }

    static void tick(MinecraftServer server) {
        if (due != server) return;
        due = null;
        KontraWorldData.save(server);
    }

    static void saved() {
        HELD.clear();
        due = null;
    }
}
