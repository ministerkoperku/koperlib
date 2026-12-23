package com.koper.koper_lib.kender;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * When the client draws moving builds: one playback clock for every body, plus the poses each body
 * got from the server, so any body can be sampled at that clock.
 *
 * <p>Each body used to run its own timeline: pop one queued pose per client tick, guess ahead when
 * the queue was empty, skip when it overflowed. Packets bunch up (the owner's log: 18 dropped poses
 * and 11 multi-tick steps in ten seconds of driving), so every body skipped and guessed on its own
 * schedule. A chassis drawn two ticks behind its wheel looks like the joint came apart; bodies in
 * step but with no slack looked like jitter. Pausing resynced them, which is why ESC "fixed" a car.
 *
 * <p>Now the clock runs a little behind the newest server tick and every body is interpolated at the
 * same fractional tick. A late or bunched packet is absorbed by the delay instead of guessed over.
 * No Minecraft here on purpose: plain data, unit tested.
 */
public final class KenderPlayback {
    private KenderPlayback() {}

    public record Pose(long tick, float[] pos, float[] rot, boolean aligned) {}

    /** {@code interpolated} is false when the clock ran past the body's last pose and it is held. */
    public record Sample(float[] pos, float[] rot, boolean aligned, boolean interpolated) {}

    /** The server tick the client is drawing, shared by every body. */
    public static final class Clock {
        // further off than this and easing back would take seconds: jump instead (join, lag spike)
        private static final double SNAP_BEHIND = 10.0, SNAP_AHEAD = 4.0;
        // how hard the clock leans toward its target each tick, and how far one tick may stretch
        private static final double GAIN = 0.15, MAX_SLOW = 0.25, MAX_FAST = 1.0;
        // a timeline that jumps back this far is a new server, not a reordered packet
        private static final long NEW_TIMELINE = 200L;

        // a single slow server tick (an integrated server saving or generating chunks while flying)
        // used up the whole one-tick slack: the ride stopped for a tick, then caught up with a jump
        // (owner 2026-11-21, "stops for under a second"). every dry buffer adds half a tick of slack,
        // up to two more ticks; ten calm seconds and it slowly goes back to the base delay
        private static final double EXTRA_STEP = 0.5, EXTRA_MAX = 2.0, EXTRA_DECAY = 0.01;
        private static final int CALM_TICKS = 200;
        // a silence shorter than this that ended while the clock held a body was jitter, not a pause
        private static final int JITTER_TICKS = 10;

        private final double delay;
        private double extra;
        private int calm;
        private boolean held;
        private double tick = Double.NaN;
        private long newest;
        private boolean heard;
        private int sinceArrival = Integer.MAX_VALUE;
        private boolean starved, snapped;

        public Clock(double delayTicks) {
            this.delay = Math.max(0.0, delayTicks);
        }

        public void arrived(long serverTick) {
            if (serverTick <= 0L) return;
            if (!heard || serverTick > newest || serverTick < newest - NEW_TIMELINE) newest = serverTick;
            // the clock had to hold a body and the server was back within half a second: the slack was
            // too small. the starved flag alone misses a two-tick gap, it reads that as an idle server
            if (held && sinceArrival <= JITTER_TICKS) grow();
            held = false;
            heard = true;
            sinceArrival = 0;
        }

        /** Moves the clock one client tick on. Returns the tick to draw, NaN before any timed pose. */
        public double advance() {
            starved = snapped = false;
            if (sinceArrival < Integer.MAX_VALUE) sinceArrival++;
            if (!heard) return tick;
            double target = newest - delay - extra;
            // measured after the normal one-tick step, or the clock settles a whole tick late and
            // the slack the delay was meant to buy is gone
            double behind = target - (tick + 1.0);
            if (Double.isNaN(tick) || behind > SNAP_BEHIND || behind < -SNAP_AHEAD) {
                tick = target;
                snapped = true;
            } else {
                tick += 1.0 + Math.max(-MAX_SLOW, Math.min(MAX_FAST, behind * GAIN));
            }
            if (tick > newest) {
                tick = newest;
                held = true;
                // the server is talking but the buffer ran dry: that is a visible hitch. a paused or
                // idle server sends nothing, and holding still then is correct, not starving
                starved = sinceArrival <= 2;
            }
            if (starved) grow();
            else if (sinceArrival <= 2 && ++calm > CALM_TICKS && extra > 0.0) {
                extra = Math.max(0.0, extra - EXTRA_DECAY);
            }
            return tick;
        }

        private void grow() {
            if (calm == 0 && extra > 0.0) return; // one dry spell grows the slack once, not every tick of it
            extra = Math.min(EXTRA_MAX, extra + EXTRA_STEP);
            calm = 0;
        }

        /** Slack added on top of the base delay after the buffer ran dry, in ticks. */
        public double extraDelay() { return extra; }

        public double tick() { return tick; }
        public long newest() { return newest; }
        public boolean starved() { return starved; }
        public boolean snapped() { return snapped; }

        public void reset() {
            tick = Double.NaN;
            newest = 0L;
            heard = false;
            sinceArrival = Integer.MAX_VALUE;
            starved = snapped = false;
            extra = 0.0;
            calm = 0;
            held = false;
        }
    }

    /** One body's recent poses, oldest first, at strictly increasing server ticks. */
    public static final class History {
        // a bit over the longest snap distance, so a caught-up clock still finds its bracket
        private static final int KEEP = 32;

        private final ArrayDeque<Pose> poses = new ArrayDeque<>();

        /** Older or repeated ticks are dropped: a stale packet must never rewind a body. */
        public synchronized boolean add(Pose pose) {
            Pose last = poses.peekLast();
            if (last != null && pose.tick() <= last.tick()) return false;
            // the server skips a body that rests (and one out of a player's range). nothing is lost on
            // the way, so a gap means it stood still: hold it until the tick before, or the whole rest
            // turns into a slow creep toward wherever it went next
            if (last != null && pose.tick() > last.tick() + 1)
                poses.addLast(new Pose(pose.tick() - 1, last.pos(), last.rot(), last.aligned()));
            poses.addLast(pose);
            while (poses.size() > KEEP) poses.pollFirst();
            return true;
        }

        /** A full resync supersedes everything heard before it. */
        public synchronized void reset(Pose... seed) {
            poses.clear();
            for (Pose pose : seed) add(pose);
        }

        public synchronized void copyFrom(History other) {
            if (other == this) return;
            ArrayDeque<Pose> copy;
            synchronized (other) { copy = new ArrayDeque<>(other.poses); }
            poses.clear();
            poses.addAll(copy);
        }

        public synchronized Pose newest() {
            return poses.peekLast();
        }

        public synchronized boolean hasAfter(double tick) {
            Pose last = poses.peekLast();
            return last != null && last.tick() > tick;
        }

        public synchronized int size() {
            return poses.size();
        }

        /**
         * The pose at {@code tick}: interpolated between the two poses around it, the oldest pose
         * if the body is newer than the clock, the newest pose held if the clock is past it. Never
         * guesses ahead. Null when nothing was heard yet.
         */
        public synchronized Sample sample(double tick) {
            return at(tick, true);
        }

        /** Same pose as {@link #sample}, read only: nothing is pruned, the playback clock keeps its poses. */
        public synchronized Sample peek(double tick) {
            return at(tick, false);
        }

        private Sample at(double tick, boolean prune) {
            if (poses.isEmpty() || Double.isNaN(tick)) return null;
            Pose before = null, after = null;
            for (Pose pose : poses) {
                if (pose.tick() <= tick) before = pose;
                else { after = pose; break; }
            }
            if (prune) prune(before);
            if (before == null) return new Sample(after.pos().clone(), after.rot().clone(), after.aligned(), true);
            if (after == null) return new Sample(before.pos().clone(), before.rot().clone(), before.aligned(), before.tick() >= Math.floor(tick));
            float t = (float) ((tick - before.tick()) / (double) (after.tick() - before.tick()));
            return new Sample(lerp(before.pos(), after.pos(), t), slerp(before.rot(), after.rot(), t),
                before.aligned() && after.aligned(), true);
        }

        // everything older than the pose the clock is on can never be drawn again
        private void prune(Pose keep) {
            if (keep == null) return;
            Iterator<Pose> it = poses.iterator();
            while (it.hasNext() && it.next() != keep) it.remove();
        }
    }

    static float[] lerp(float[] a, float[] b, float t) {
        return new float[]{a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t};
    }

    /** Shortest-arc slerp. Planes turn over two radians a tick, nlerp visibly bends there. */
    static float[] slerp(float[] a, float[] b, float t) {
        double ax = a[0], ay = a[1], az = a[2], aw = a[3];
        double bx = b[0], by = b[1], bz = b[2], bw = b[3];
        double dot = ax * bx + ay * by + az * bz + aw * bw;
        if (dot < 0.0) { dot = -dot; bx = -bx; by = -by; bz = -bz; bw = -bw; }
        double s0, s1;
        if (dot > 0.9995) {
            s0 = 1.0 - t;
            s1 = t;
        } else {
            double theta0 = Math.acos(Math.min(1.0, dot));
            double sin0 = Math.sin(theta0);
            s0 = Math.sin((1.0 - t) * theta0) / sin0;
            s1 = Math.sin(t * theta0) / sin0;
        }
        double x = s0 * ax + s1 * bx, y = s0 * ay + s1 * by, z = s0 * az + s1 * bz, w = s0 * aw + s1 * bw;
        double len = Math.sqrt(x * x + y * y + z * z + w * w);
        if (!(len > 1.0e-9)) return b.clone();
        return new float[]{(float) (x / len), (float) (y / len), (float) (z / len), (float) (w / len)};
    }
}
