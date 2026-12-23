package com.koper.koper_lib.api.simu;

import com.koper.koper_lib.api.simu.core.SimuKeyedNetwork;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;

import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Per-level home of simulation networks. A mod asks for its network by id, edits it from block
 * callbacks, and KoperLib steps every network once per server tick inside a shared time budget.
 *
 * <p>Saving is the owning mod's job for now (it knows what its nodes are).
 * Everything is dropped when the server stops.
 *
 * <pre>{@code
 * KoperPipes<SimuKey> pipes = KoperSimu.get(level, MY_PIPES, KoperPipes::new);
 * pipes.pipe(SimuKey.world(pos), pos.getY());
 * }</pre>
 */
public final class KoperSimu {
    /** Something that steps once per tick. {@link SimuKeyedNetwork} and the presets adapt with a lambda. */
    public interface Steppable { int tick(long budgetNanos); }

    /** A network registered here that wants to hear when one of its level's chunks unloads. */
    public interface ChunkAware { void chunkUnloaded(int chunkX, int chunkZ); }

    private static final long DEFAULT_BUDGET_NANOS = 2_000_000L;
    private static final Map<ServerLevel, Map<Identifier, Entry>> LEVELS = new IdentityHashMap<>();
    private static final Map<ServerLevel, java.util.List<SimuChunks>> CHUNK_TRACKERS = new IdentityHashMap<>();
    private static final java.util.List<SimuSave> SAVES = new java.util.ArrayList<>();
    private static int ticksSinceDirty;
    private static long budgetNanos = DEFAULT_BUDGET_NANOS;
    private static boolean hooked;

    private record Entry(Object network, Steppable stepper) {}

    private KoperSimu() {}

    /** The level's network for {@code id}, created on first use. Server thread only. */
    @SuppressWarnings("unchecked")
    public static <T> T get(ServerLevel level, Identifier id, Supplier<T> factory, java.util.function.Function<T, Steppable> stepper) {
        hook();
        Map<Identifier, Entry> networks = LEVELS.computeIfAbsent(level, ignored -> new LinkedHashMap<>());
        Entry entry = networks.get(id);
        if (entry == null) {
            T created = factory.get();
            entry = new Entry(created, stepper.apply(created));
            networks.put(id, entry);
        }
        return (T) entry.network();
    }

    /** {@link #get(ServerLevel, Identifier, Supplier, java.util.function.Function)} for the pipe preset. */
    public static com.koper.koper_lib.api.simu.pipe.KoperPipes<SimuKey> pipes(ServerLevel level, Identifier id) {
        return get(level, id, com.koper.koper_lib.api.simu.pipe.KoperPipes::new, p -> p::tick);
    }

    /** The electricity preset, stepped every tick like the pipes. */
    public static com.koper.koper_lib.api.simu.power.KoperPower<SimuKey> power(ServerLevel level, Identifier id) {
        return get(level, id, com.koper.koper_lib.api.simu.power.KoperPower::new, p -> p::tick);
    }

    /** The kinetic preset. It solves lazily on query, so the tick has nothing to do for it. */
    public static com.koper.koper_lib.api.simu.kinetic.KoperKinetics<SimuKey> kinetics(ServerLevel level, Identifier id) {
        return get(level, id, com.koper.koper_lib.api.simu.kinetic.KoperKinetics::new, k -> budget -> 0);
    }

    /** The signal preset: one tick of the event queue per server tick, nothing when quiet. */
    public static com.koper.koper_lib.api.simu.signal.KoperSignals<SimuKey> signals(ServerLevel level, Identifier id) {
        return get(level, id, com.koper.koper_lib.api.simu.signal.KoperSignals::new, s -> budget -> s.tick());
    }

    /** Gas in the level's air (see {@link com.koper.koper_lib.api.simu.gas.KoperGas}), ticked every tick. */
    public static com.koper.koper_lib.api.simu.gas.KoperGas gas(ServerLevel level, Identifier id) {
        return get(level, id, () -> com.koper.koper_lib.api.simu.gas.KoperGas.inLevel(level,
                com.koper.koper_lib.api.simu.gas.KoperGas.DEFAULT_SKY_LOSS), g -> budget -> g.tick());
    }

    /** Item logistics: packets of {@code P} on timed, limited links, ticked every tick. */
    public static <P> com.koper.koper_lib.api.simu.route.KoperRoutes<SimuKey, P> routes(ServerLevel level, Identifier id) {
        return get(level, id, com.koper.koper_lib.api.simu.route.KoperRoutes<SimuKey, P>::new, r -> budget -> r.tick());
    }

    /**
     * Unloads the network's world nodes with their chunks from now on. Returns the tracker the mod tells
     * about placed and broken blocks. Server thread only.
     */
    public static SimuChunks unloadWithChunks(ServerLevel level, SimuKeyedNetwork<SimuKey> network) {
        hook();
        SimuChunks chunks = new SimuChunks(network);
        CHUNK_TRACKERS.computeIfAbsent(level, ignored -> new java.util.ArrayList<>()).add(chunks);
        return chunks;
    }

    /**
     * Saves the network's amounts with the level (one file per {@code id} in its data folder) and loads
     * them back now: live nodes get theirs at once, the rest when they are put. Calling it again for the
     * same network does nothing. Edges and setup are not saved; the blocks rebuild those on load.
     */
    public static void persist(ServerLevel level, Identifier id, SimuKeyedNetwork<SimuKey> network) {
        hook();
        SimuSave save = level.getDataStorage().computeIfAbsent(SimuSave.type(id));
        save.adopt(network);
        if (!SAVES.contains(save)) SAVES.add(save);
    }

    /** Null when the level never asked for it. */
    @SuppressWarnings("unchecked")
    public static <T> T find(ServerLevel level, Identifier id) {
        Map<Identifier, Entry> networks = LEVELS.get(level);
        Entry entry = networks == null ? null : networks.get(id);
        return entry == null ? null : (T) entry.network();
    }

    /** Total time all networks of one level may use per tick. Default 2 ms. */
    public static void budget(long nanosPerLevel) { budgetNanos = Math.max(100_000L, nanosPerLevel); }

    private static void tickAll() {
        // amounts move every tick, nobody calls setDirty for them. once a second is plenty: the
        // storage only writes on autosave anyway
        if (!SAVES.isEmpty() && ++ticksSinceDirty >= 20) {
            ticksSinceDirty = 0;
            for (SimuSave save : SAVES) save.setDirty();
        }
        for (Map<Identifier, Entry> networks : LEVELS.values()) {
            if (networks.isEmpty()) continue;
            long start = System.nanoTime();
            for (Entry entry : networks.values()) {
                long left = budgetNanos - (System.nanoTime() - start);
                // even an empty budget steps one island, so a network can't starve forever
                entry.stepper().tick(Math.max(0, left));
            }
        }
    }

    private static synchronized void hook() {
        if (hooked) return;
        hooked = true;
        ServerTickEvents.END_SERVER_TICK.register(server -> tickAll());
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            LEVELS.clear();
            CHUNK_TRACKERS.clear();
            SAVES.clear();
        });
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
            var at = chunk.getPos();
            var trackers = CHUNK_TRACKERS.get(level);
            if (trackers != null) for (SimuChunks tracker : trackers) tracker.unloadChunk(at.x(), at.z());
            var networks = LEVELS.get(level);
            if (networks != null)
                for (Entry entry : networks.values())
                    if (entry.network() instanceof ChunkAware aware) aware.chunkUnloaded(at.x(), at.z());
        });
    }
}
