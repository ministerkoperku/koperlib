package com.koper.koper_lib.physics.body;

import com.koper.koper_lib.coremod.KoperCore;
import com.koper.koper_lib.panama.KoperPhysBridge;
import com.koper.koper_lib.physics.KontraEntry;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.KoperPhysicsEvents;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// who pushes which body. the engine calls runNative from its physics thread for every body marked
// pushed; engines that can't do that get the pusher run from the server tick instead (serverTick).
//
// pushers are keyed by kontra id and die with the body. one body can carry several under their own
// names (a gyro and a balloon on one ship), their pushes add up; the unnamed one is key "". a body restored from disk comes back under a
// new id (ON_RESTORE) — re-attach there, same as seats. a split-off child starts unpushed.
public final class KhysPushers {

    private KhysPushers() {}

    private static final Map<Long, Map<String, KhysPusher>> PUSHERS = new ConcurrentHashMap<>();
    // bodies whose engine said "can't do it on my thread" — run on the server tick instead
    private static final Set<Long> SERVER_SIDE = ConcurrentHashMap.newKeySet();
    // one log line per body that throws, not sixty a second
    private static final Set<Long> COMPLAINED = ConcurrentHashMap.newKeySet();

    private static volatile boolean wired;

    public static void attach(long kontraId, KhysPusher pusher) { attach(kontraId, "", pusher); }

    public static void attach(long kontraId, String key, KhysPusher pusher) {
        if (pusher == null) { detach(kontraId, key); return; }
        wire();
        KontraEntry entry = KoperPhys.all().get(kontraId);
        if (entry == null) return;
        boolean fresh = !PUSHERS.containsKey(kontraId);
        PUSHERS.computeIfAbsent(kontraId, id -> new ConcurrentHashMap<>()).put(key, pusher);
        COMPLAINED.remove(kontraId);
        if (!fresh) return;
        if (KoperPhysBridge.setPushed(entry.worldHandle(), kontraId, true)) SERVER_SIDE.remove(kontraId);
        else SERVER_SIDE.add(kontraId);
    }

    // drops every pusher of the body
    public static void detach(long kontraId) {
        if (PUSHERS.remove(kontraId) == null) return;
        unmark(kontraId);
    }

    public static void detach(long kontraId, String key) {
        Map<String, KhysPusher> named = PUSHERS.get(kontraId);
        if (named == null || named.remove(key) == null) return;
        if (named.isEmpty() && PUSHERS.remove(kontraId, named)) unmark(kontraId);
    }

    private static void unmark(long kontraId) {
        KontraEntry entry = KoperPhys.all().get(kontraId);
        if (entry != null) {
            KoperPhysBridge.setPushed(entry.worldHandle(), kontraId, false);
            if (SERVER_SIDE.remove(kontraId))
                KoperPhysBridge.setHeldPush(entry.worldHandle(), kontraId, 0, 0, 0, 0, 0, 0);
        }
        SERVER_SIDE.remove(kontraId);
        COMPLAINED.remove(kontraId);
    }

    // session end (KoperPhys.clearAll). the native worlds are gone, and ids restart at 1 in the next
    // world: a stale entry made attach think the restored body was already marked pushed, so it never
    // was and a balloon or gyro did nothing after leaving and reopening the world
    public static void clear() {
        PUSHERS.clear();
        SERVER_SIDE.clear();
        COMPLAINED.clear();
    }

    public static KhysPusher of(long kontraId) { return of(kontraId, ""); }

    public static KhysPusher of(long kontraId, String key) {
        Map<String, KhysPusher> named = PUSHERS.get(kontraId);
        return named == null ? null : named.get(key);
    }

    // PHYSICS THREAD. out = force xyz, torque xyz. never throws
    public static void runNative(long kontraId, float[] state, float[] out) {
        Map<String, KhysPusher> pusher = PUSHERS.get(kontraId);
        if (pusher == null || pusher.isEmpty()) return;
        KhysPush push = run(kontraId, pusher, new KhysBodyState(kontraId, state));
        if (push == null) return;
        out[0] = (float) push.force().x();  out[1] = (float) push.force().y();  out[2] = (float) push.force().z();
        out[3] = (float) push.torque().x(); out[4] = (float) push.torque().y(); out[5] = (float) push.torque().z();
    }

    // SERVER THREAD, once per tick, from KoperPhys.tickAll — the fallback for engines without a pusher
    // hook. result is held for the whole tick, which is the closest a 20Hz caller gets to 60Hz
    public static void serverTick() {
        if (SERVER_SIDE.isEmpty()) return;
        for (long id : SERVER_SIDE) {
            Map<String, KhysPusher> pusher = PUSHERS.get(id);
            KontraEntry entry = KoperPhys.all().get(id);
            if (pusher == null || entry == null) continue;
            KhysBody body = KhysBody.of(id);
            if (body == null) continue;
            KhysPush push = run(id, pusher, body.state());
            if (push == null) continue;
            KoperPhysBridge.setHeldPush(entry.worldHandle(), id,
                (float) push.force().x(), (float) push.force().y(), (float) push.force().z(),
                (float) push.torque().x(), (float) push.torque().y(), (float) push.torque().z());
        }
    }

    private static KhysPush run(long id, Map<String, KhysPusher> pushers, KhysBodyState state) {
        try {
            KhysPush push = new KhysPush(state);
            for (KhysPusher pusher : pushers.values()) pusher.push(state, push);
            return push;
        } catch (Throwable error) {
            if (COMPLAINED.add(id))
                KoperCore.LOGGER.error("[Khysics] pusher on kontra {} threw — its push is skipped until it stops", id, error);
            return null;
        }
    }

    private static synchronized void wire() {
        if (wired) return;
        wired = true;
        KoperPhysicsEvents.ON_DESTROY.add(id -> {
            PUSHERS.remove(id);
            SERVER_SIDE.remove(id);
            COMPLAINED.remove(id);
        });
    }
}
