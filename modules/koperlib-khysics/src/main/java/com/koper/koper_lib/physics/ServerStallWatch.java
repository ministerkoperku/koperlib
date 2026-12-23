package com.koper.koper_lib.physics;

import com.koper.koper_lib.coremod.KoperCore;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

/**
 * Says what the server thread was doing when a tick hangs. "Can't keep up, 189 ticks behind" names
 * no culprit, and a freeze in play cannot be asked to happen again under a profiler: when no new
 * tick has started for {@link #STALL_MS}, the server thread's stack goes to the log, again every
 * {@link #REPEAT_MS} while it lasts, and the gap's length once the next tick starts.
 */
public final class ServerStallWatch {
    private static final long STALL_MS = 400, REPEAT_MS = 1500;
    private static final int MAX_FRAMES = 45, MAX_REPORTS = 8;
    private static volatile Thread serverThread;
    private static volatile net.minecraft.server.MinecraftServer server;
    private static volatile long tickStart; // 0 while no server runs
    private static volatile boolean running;
    private static volatile boolean stopped;
    private static final long STOP_MS = 20_000;

    private ServerStallWatch() {}

    public static void init() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            serverThread = server.getRunningThread();
            ServerStallWatch.server = server;
            running = true;
            Thread watch = new Thread(ServerStallWatch::watch, "KoperLib stall watch");
            watch.setDaemon(true);
            watch.start();
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            running = false;
            tickStart = 0;
            stopped = false;
            Thread watch = new Thread(ServerStallWatch::watchStop, "KoperLib stop watch");
            watch.setDaemon(true);
            watch.start();
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> stopped = true);
        // only the start: chunk work the server thread does between two ticks hangs it just the same
        ServerTickEvents.START_SERVER_TICK.register(server -> tickStart = System.nanoTime());
    }

    // a shutdown that hangs in "Saving worlds" logs nothing and has to be killed from the panel.
    // after STOP_MS every thread that is doing something goes to the log, three times at most
    private static void watchStop() {
        for (int round = 1; round <= 3; round++) {
            try { Thread.sleep(STOP_MS); } catch (InterruptedException stop) { return; }
            if (stopped) return;
            StringBuilder out = new StringBuilder();
            for (var entry : Thread.getAllStackTraces().entrySet()) {
                StackTraceElement[] stack = entry.getValue();
                if (stack.length == 0 || parked(stack) && entry.getKey() != serverThread) continue;
                out.append("\n\"").append(entry.getKey().getName()).append("\" ").append(entry.getKey().getState());
                for (int i = 0; i < stack.length && i < MAX_FRAMES; i++) out.append("\n\tat ").append(stack[i]);
            }
            KoperCore.LOGGER.error("[ServerStall] the server has been stopping for {} s, still working: {}, busy threads:{}",
                round * STOP_MS / 1000, pendingWork(), out);
        }
    }

    // stopServer waits while any level's ChunkMap.hasWork(): say which of its parts never empties
    private static String pendingWork() {
        var current = server;
        if (current == null) return "?";
        StringBuilder out = new StringBuilder();
        for (var level : current.getAllLevels()) {
            var map = level.getChunkSource().chunkMap;
            StringBuilder parts = new StringBuilder();
            try {
                for (String name : new String[] {"lightEngine", "pendingUnloads", "updatingChunkMap", "poiManager", "toDrop",
                        "unloadQueue", "worldgenTaskDispatcher", "lightTaskDispatcher", "distanceManager"}) {
                    var field = net.minecraft.server.level.ChunkMap.class.getDeclaredField(name);
                    field.setAccessible(true);
                    Object value = field.get(map);
                    boolean busy = switch (value) {
                        case net.minecraft.server.level.ThreadedLevelLightEngine light -> light.hasLightWork();
                        case java.util.Map<?, ?> m -> !m.isEmpty();
                        case java.util.Collection<?> c -> !c.isEmpty();
                        default -> {
                            String method = name.equals("distanceManager") ? "hasTickets" : "hasWork";
                            var m = findMethod(value.getClass(), method);
                            yield m != null && (boolean) m.invoke(value);
                        }
                    };
                    if (busy) parts.append(name).append(name.equals("distanceManager") ? "(tickets) " : " ");
                }
            } catch (ReflectiveOperationException | RuntimeException error) {
                parts.append("<").append(error).append(">");
            }
            if (!parts.isEmpty()) out.append(level.dimension().identifier()).append(": ").append(parts.toString().trim()).append("; ");
        }
        return out.isEmpty() ? "nothing in the chunk maps" : out.toString();
    }

    private static java.lang.reflect.Method findMethod(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass())
            for (var m : c.getDeclaredMethods())
                if (m.getName().equals(name) && m.getParameterCount() == 0) { m.setAccessible(true); return m; }
        return null;
    }

    // idle pool threads: parked or waiting with nothing of the game's own on top
    private static boolean parked(StackTraceElement[] stack) {
        String top = stack[0].getClassName() + "." + stack[0].getMethodName();
        if (!(top.startsWith("jdk.internal.misc.Unsafe.park") || top.startsWith("java.lang.Object.wait")
                || top.startsWith("java.lang.Thread.sleep") || top.contains("epollWait") || top.contains("accept")))
            return false;
        for (int i = 0; i < stack.length && i < 12; i++) {
            String c = stack[i].getClassName();
            if (c.contains("ForkJoinPool") || c.contains("ThreadPoolExecutor") || c.contains("TaskQueue")
                    || c.contains("ScheduledThreadPool") || c.contains("Selector") || c.contains("ReferenceQueue")) return true;
        }
        return false;
    }

    private static void watch() {
        long reportedTick = 0, lastReport = 0;
        int reports = 0;
        while (running) {
            try { Thread.sleep(100); } catch (InterruptedException stop) { return; }
            long start = tickStart;
            Thread thread = serverThread;
            if (start == 0 || thread == null) continue;
            // a paused single player game runs no ticks on purpose. the stack check below missed it
            // whenever the sample landed in tickPaused or between two calls, and a pause menu left
            // open for two minutes was logged as a 102 second hang
            var running = server;
            if (running != null && (running.isPaused()
                    // a dedicated server with nobody on it stops ticking after a while (pause-when-empty-seconds)
                    || running.isDedicatedServer() && running.getPlayerCount() == 0)) { tickStart = System.nanoTime(); continue; }
            long now = System.nanoTime();
            if (start != reportedTick && reportedTick != 0) {
                KoperCore.LOGGER.error("[ServerStall] the next tick started {} ms after that one",
                    (start - reportedTick) / 1_000_000);
                reportedTick = 0;
                reports = 0;
            }
            long age = (now - start) / 1_000_000;
            // MAX_REPORTS: a server that stops ticking for good (shutdown, a debugger) is not a stall to repeat forever
            if (age < STALL_MS || reports >= MAX_REPORTS
                    || (start == reportedTick && (now - lastReport) / 1_000_000 < REPEAT_MS)) continue;
            reports++;
            StackTraceElement[] stack = thread.getStackTrace();
            // a paused game starts no ticks and sits in the wait between them: idle, not hung
            boolean idle = false;
            for (int i = 0; i < stack.length && i < 8; i++)
                if (stack[i].getMethodName().equals("waitUntilNextTick")
                        // Fabric's client gametests hold the server between ticks on purpose
                        || stack[i].getMethodName().equals("enterPhase")) idle = true;
            if (idle) { reports--; continue; }
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < stack.length && i < MAX_FRAMES; i++) out.append("\n\tat ").append(stack[i]);
            if (stack.length > MAX_FRAMES) out.append("\n\t... ").append(stack.length - MAX_FRAMES).append(" more");
            KoperCore.LOGGER.error("[ServerStall] no new server tick for {} ms, the server thread is here:{}", age, out);
            reportedTick = start;
            lastReport = now;
        }
    }
}
