package com.koper.koper_lib.physics.world;

import com.koper.koper_lib.coremod.KoperCore;
import net.minecraft.server.level.ServerLevel;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongConsumer;
import java.util.function.ToLongFunction;

/**
 * The physics worlds of one server session: level keys, native world handles and which bodies live
 * in which level.
 *
 * <p>These were three loose maps on {@code KoperPhys}. "Does this level have bodies" walked every
 * body on every world block change; it is one map hit now, and a session closes all of its worlds in
 * one call.
 */
public final class KhysWorlds {

    private volatile String save = "default";
    private final Map<ServerLevel, String> keys = new ConcurrentHashMap<>();
    private final Map<String, Long> handles = new ConcurrentHashMap<>();
    private final Map<String, Set<Long>> bodies = new ConcurrentHashMap<>();
    private final Set<String> failed = ConcurrentHashMap.newKeySet();

    /** Save name, part of every key so world A's overworld is not world B's. Set before any level is keyed. */
    public void save(String name) {
        if (!keys.isEmpty())
            throw new IllegalStateException("Khysics world save changed to " + name + " while levels are keyed under " + save);
        save = name;
    }

    public String key(ServerLevel level) {
        // get first: the computeIfAbsent lambda captures this, so it was a fresh object on every
        // isLoaded / setBlock / shape update that asked for the key
        LastKey last = this.last;
        if (last != null && last.level() == level) return last.key();
        String key = keys.get(level);
        if (key == null) key = keys.computeIfAbsent(level, l -> save + "/" + l.dimension().identifier());
        this.last = new LastKey(level, key);
        return key;
    }

    // one level asks over and over (every block read): skip even the map for it
    private record LastKey(ServerLevel level, String key) {}
    private volatile LastKey last;

    /** The level for a key, among the levels this session has keyed. */
    public ServerLevel level(String key) {
        for (var e : keys.entrySet()) if (e.getValue().equals(key)) return e.getKey();
        return null;
    }

    /**
     * The native world of the level, created on first use, or -1 when creation failed. A failure is
     * reported once per level as an error naming the level; the level then has no physics.
     */
    public long handle(ServerLevel level, ToLongFunction<ServerLevel> create) {
        String key = key(level);
        Long existing = handles.get(key);
        if (existing != null) return existing;
        synchronized (handles) {
            existing = handles.get(key);
            if (existing != null) return existing;
            if (failed.contains(key)) return -1L;
            long created = create.applyAsLong(level);
            if (created <= 0) {
                failed.add(key);
                KoperCore.LOGGER.error("[KoperPhys] physics does not work in {}: creating its physics world returned {}. "
                    + "Is the native library missing koper_khysics_* exports? (cd engine && cargo build --release)", key, created);
                return -1L;
            }
            handles.put(key, created);
            KoperCore.LOGGER.info("[KoperPhys] physics world {} created for {}", created, key);
            return created;
        }
    }

    /** Native world of a level that has at least one body, or -1. */
    public long handleIfBodies(ServerLevel level) {
        String key = key(level);
        Set<Long> live = bodies.get(key);
        if (live == null || live.isEmpty()) return -1L;
        Long handle = handles.get(key);
        return handle != null ? handle : -1L;
    }

    public Map<String, Long> handles() {
        return java.util.Collections.unmodifiableMap(handles);
    }

    public void bodyAdded(String levelKey, long body) {
        bodies.computeIfAbsent(levelKey, ignored -> ConcurrentHashMap.newKeySet()).add(body);
    }

    public void bodyRemoved(String levelKey, long body) {
        Set<Long> live = bodies.get(levelKey);
        if (live != null) live.remove(body);
    }

    public int bodyCount(String levelKey) {
        Set<Long> live = bodies.get(levelKey);
        return live == null ? 0 : live.size();
    }

    /** Destroys every native world and forgets the session. */
    public void close(LongConsumer destroy) {
        RuntimeException first = null;
        for (long handle : handles.values()) {
            try { destroy.accept(handle); }
            catch (RuntimeException failed) {
                KoperCore.LOGGER.error("[KoperPhys] destroying physics world {} failed", handle, failed);
                if (first == null) first = failed;
            }
        }
        handles.clear();
        keys.clear();
        last = null;
        bodies.clear();
        failed.clear();
        save = "default";
        if (first != null) throw first;
    }
}
