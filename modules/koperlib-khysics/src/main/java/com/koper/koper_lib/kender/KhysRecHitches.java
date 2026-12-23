package com.koper.koper_lib.kender;

import com.koper.koper_lib.api.core.KoperRec;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Locale;

// client stalls (owner 2026-11-28: 200 fps on a ship, then a stall of a second or more). the server has
// ServerStallWatch, the client had nothing. a watcher thread notices a frame still not done after STUCK_MS
// and logs where the render thread stands, always, as [ClientStall]: the log says which code held the
// game. while a KoperRec recording runs, every frame over SLOW_MS also goes into it with the GC and the
// server's tick time
public final class KhysRecHitches {
    // a frame missing longer than PAUSED_MS is a minimised window or a world change, not a stall
    static final long SLOW_MS = 80, STUCK_MS = 250, PAUSED_MS = 60_000;
    private static final int STACK_DEPTH = 28;

    private static volatile long frameAt;
    private static volatile Thread renderThread;
    private static volatile boolean frameDumped;
    private static long gcCount, gcMillis;
    private static boolean registered, recording;

    private KhysRecHitches() {}

    public static synchronized void register() {
        if (registered) return;
        registered = true;
        LevelRenderEvents.COLLECT_SUBMITS.register(context -> frame());
        Thread watcher = new Thread(KhysRecHitches::watch, "KoperRec hitch watcher");
        watcher.setDaemon(true);
        watcher.start();
    }

    // render thread, once a frame
    private static void frame() {
        long now = System.nanoTime();
        long before = frameAt;
        frameAt = now;
        frameDumped = false;
        if (renderThread == null) renderThread = Thread.currentThread();
        if (!KoperRec.on()) {
            recording = false;
            return;
        }
        if (!recording) {
            recording = true;
            gcSince();
            return;
        }
        long ms = (now - before) / 1_000_000L;
        if (before == 0 || ms < SLOW_MS) return;
        long[] gc = gcSince();
        Minecraft mc = Minecraft.getInstance();
        var server = mc.getSingleplayerServer();
        KoperRec.log("hitch", () -> String.format(Locale.ROOT, "frame %d ms, gc %d runs %d ms, server tick avg %.1f ms, bodies %d, fps %d",
            ms, gc[0], gc[1], server == null ? -1.0 : server.getAverageTickTimeNanos() / 1e6,
            KenderClientState.all().size(), mc.getFps()));
    }

    private static long[] gcSince() {
        long count = 0, millis = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            count += Math.max(0, bean.getCollectionCount());
            millis += Math.max(0, bean.getCollectionTime());
        }
        long[] delta = {count - gcCount, millis - gcMillis};
        gcCount = count;
        gcMillis = millis;
        return delta;
    }

    private static void watch() {
        while (true) {
            try {
                Thread.sleep(25);
                long now = System.nanoTime();
                Thread render = renderThread;
                long since = (now - frameAt) / 1_000_000L;
                // no world or a screen up (loading, title) draws no world frames: not a stall
                Minecraft mc = Minecraft.getInstance();
                if (mc.level == null || mc.gui.screen() != null) continue;
                if (render != null && !frameDumped && frameAt != 0 && since > STUCK_MS && since < PAUSED_MS) {
                    frameDumped = true;
                    String stack = stack(render);
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[ClientStall] no new frame for {} ms, the render thread is here:{}", since, stack);
                    KoperRec.log("hitch-stack", () -> "frame stuck over " + STUCK_MS + " ms, render thread at:" + stack);
                }
            } catch (InterruptedException stop) {
                return;
            } catch (Throwable broken) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KoperRec] hitch watcher failed, stalls are not traced in recordings any more", broken);
                return;
            }
        }
    }

    private static String stack(Thread thread) {
        StringBuilder out = new StringBuilder();
        StackTraceElement[] frames = thread.getStackTrace();
        for (int i = 0; i < Math.min(STACK_DEPTH, frames.length); i++) out.append("\n      at ").append(frames[i]);
        return out.toString();
    }
}
