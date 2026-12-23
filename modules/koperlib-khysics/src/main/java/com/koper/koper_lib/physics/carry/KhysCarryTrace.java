package com.koper.koper_lib.physics.carry;

import com.koper.koper_lib.coremod.KoperCore;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Every place where carry moves an entity by a jump instead of a step: session corrections, session
 * leaves, releases by the body, client unframes. A jump over {@link #LOUD} blocks is logged as a WARN
 * with the reason; the last events stay readable for tests.
 */
public final class KhysCarryTrace {

    public static final double LOUD = 0.75;
    private static final boolean ALL = Boolean.getBoolean("koperlib.carryTraceAll");
    private static final int KEEP = 256;
    private static final Deque<String> RECENT = new ArrayDeque<>();
    private static long jumps;

    private KhysCarryTrace() {}

    /** One carry event; {@code jump} is how far it moved the entity, 0 when it did not move it. */
    public static synchronized void event(boolean client, String kind, int entity, double jump, String detail) {
        String line = String.format(java.util.Locale.ROOT, "%s %s #%d jump %.2f %s", client ? "C" : "S", kind, entity, jump, detail);
        RECENT.addLast(line);
        while (RECENT.size() > KEEP) RECENT.removeFirst();
        // the rare transitions go to the log too: without them a teleport report shows the jump but not why
        // the ride or the session ended right before it
        // session starts and ends too: on the MechanikaCraft server (owner 2026-12-11) riders fell off fast planes
        // and the log could not say whether a session had ever started. -Dkoperlib.carryTraceAll=true logs every event
        if (jump <= LOUD && (ALL || kind.startsWith("release") || kind.startsWith("session-leave") || kind.startsWith("session-reject")
                || kind.startsWith("session-start") || kind.startsWith("session-first") || kind.startsWith("session-init")
                || kind.startsWith("session-left") || kind.startsWith("handover")))
            KoperCore.LOGGER.info("[Khysics] carry {}", line);
        if (jump > LOUD) {
            jumps++;
            KoperCore.LOGGER.warn("[Khysics] carry moved an entity {} blocks in one step: {}", String.format(java.util.Locale.ROOT, "%.2f", jump), line);
        }
    }

    public static synchronized long jumps() { return jumps; }
    public static synchronized java.util.List<String> recent() { return java.util.List.copyOf(RECENT); }
    public static synchronized void clear() { RECENT.clear(); jumps = 0; }
}
