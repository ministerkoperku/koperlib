package com.koper.koper_lib.api.simu;

import com.koper.koper_lib.api.simu.core.SimuKeyedNetwork;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

/**
 * Takes a network's world nodes out when their chunk unloads, so a mod only has to place them again
 * when the block loads (its contents and setup come back with {@code put}, see
 * {@link SimuKeyedNetwork#unload}). Nodes on physics bodies ({@code body >= 0}) are not tracked: they
 * live in their body's grid, not in a chunk.
 *
 * <pre>{@code
 * SimuChunks chunks = KoperSimu.unloadWithChunks(level, pipes.keyed());
 * // onPlace / onLoad:  pipes.pipe(key, y);  chunks.placed(key);
 * // onRemove:          chunks.removed(key);  spill(pipes.remove(key));
 * }</pre>
 */
public final class SimuChunks {
    private final SimuKeyedNetwork<SimuKey> network;
    // chunk -> packed positions of the world nodes in it
    private final Long2ObjectOpenHashMap<LongOpenHashSet> byChunk = new Long2ObjectOpenHashMap<>();

    public SimuChunks(SimuKeyedNetwork<SimuKey> network) { this.network = network; }

    public SimuKeyedNetwork<SimuKey> network() { return network; }

    /** Call after putting a node. Body keys are ignored. */
    public void placed(SimuKey key) {
        if (!key.inWorld()) return;
        byChunk.computeIfAbsent(chunkOf(key.pos()), c -> new LongOpenHashSet()).add(key.pos());
    }

    /** Call when the block is broken (not when it unloads). */
    public void removed(SimuKey key) {
        if (!key.inWorld()) return;
        long chunk = chunkOf(key.pos());
        LongOpenHashSet in = byChunk.get(chunk);
        if (in != null && in.remove(key.pos()) && in.isEmpty()) byChunk.remove(chunk);
    }

    /** Unloads every tracked node in the chunk; returns how many. KoperSimu calls this on chunk unload. */
    public int unloadChunk(int chunkX, int chunkZ) {
        LongOpenHashSet in = byChunk.remove(ChunkPos.pack(chunkX, chunkZ));
        if (in == null) return 0;
        var it = in.iterator();
        while (it.hasNext()) network.unload(new SimuKey(SimuKey.WORLD, it.nextLong()));
        return in.size();
    }

    public int trackedChunks() { return byChunk.size(); }

    private static long chunkOf(long pos) {
        return ChunkPos.pack(BlockPos.getX(pos) >> 4, BlockPos.getZ(pos) >> 4);
    }
}
