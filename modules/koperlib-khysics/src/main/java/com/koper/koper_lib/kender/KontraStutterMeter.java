package com.koper.koper_lib.kender;

// counts what can still make a moving build stutter on screen now that every body runs on one clock:
// a client tick where the playback buffer ran dry while the server was talking (the build holds still
// for a tick), a jump of the clock (join, lag spike, long hitch) and a pose that came in for a tick we
// already had. every 10 s with anything to report it writes one line, so a player's log says whether
// the network timing or something else is behind the jitter
final class KontraStutterMeter {
    private KontraStutterMeter() {}

    private static int ticks, starved, snapped, duplicate;
    private static long lastReport = System.nanoTime();

    static void arrived(boolean staleOrDuplicate) {
        if (staleOrDuplicate) duplicate++;
    }

    static void clock(boolean ranDry, boolean jumped) {
        ticks++;
        if (ranDry) starved++;
        if (jumped) snapped++;
        long now = System.nanoTime();
        if (now - lastReport < 10_000_000_000L) return;
        lastReport = now;
        if (starved + snapped + duplicate > 0)
            com.koper.koper_lib.coremod.KoperCore.LOGGER.info(
                "[KontraStutter] last 10 s over {} client ticks: {} with the playback buffer dry, {} clock jumps, {} stale or repeated poses",
                ticks, starved, snapped, duplicate);
        ticks = starved = snapped = duplicate = 0;
    }
}
