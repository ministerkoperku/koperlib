package com.koper.koper_lib.physics;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * The pose a client gets for server tick N, taken at the time tick N was due rather than when it ran.
 *
 * <p>The physics thread steps on its own wall clock and each server tick sends the newest pose with
 * the tick number on it. Server ticks are not evenly spaced: after a slow tick (a save, chunks made
 * in flight, a GC) the server runs its missed ticks back to back. Those ticks then carry the same
 * pose, or a pose holding two ticks of motion, and the client, drawing one tick per tick number,
 * showed the ride standing still for a tick and then jumping (owner 2026-11-21, measured in the
 * ride-smooth omni scenario: the drawn body held for a whole tick right after every long tick).
 *
 * <p>Here every pulled pose is kept with the time it was pulled, and the pose sent for a tick is the
 * one interpolated at that tick's due time: the previous due time plus 50 ms, never later than now
 * and never more than {@link #MAX_LAG_NANOS} behind it. Server logic keeps using the newest pose;
 * only what the clients are told about is resampled. Plain data, unit tested.
 */
public final class KhysPoseSchedule {
    static final long TICK_NANOS = 50_000_000L;
    // a server that stays slow is not caught up with forever: past this the due time just follows it
    static final long MAX_LAG_NANOS = 250_000_000L;
    // a jump further than this between two pulls is a teleport, never smeared over. it grows with the
    // time between them so a plane doing a hundred blocks a second is still a plane
    private static final float TELEPORT = 8f, TELEPORT_SPEED = 300f;
    private static final int KEEP = 8;

    private record Sample(long at, float[] pos, float[] rot) {}

    private final Map<Long, ArrayDeque<Sample>> history = new HashMap<>();
    private long due = Long.MIN_VALUE;

    /** Moves the due time on by one tick; call once per server tick before {@link #pulled}. */
    public long tick(long nowNanos) {
        if (due == Long.MIN_VALUE) due = nowNanos;
        else due += TICK_NANOS;
        if (due > nowNanos) due = nowNanos;
        if (nowNanos - due > MAX_LAG_NANOS) due = nowNanos - MAX_LAG_NANOS;
        return due;
    }

    public long due() { return due; }

    /**
     * Records a pose pulled now and returns the pose to send for this tick, {@code [x, y, z, qx, qy, qz, qw]}.
     * {@code teleported} drops what came before, so a set pose is never blended with the old one.
     */
    public float[] pulled(long id, long nowNanos, float[] pos, float[] rot, boolean teleported) {
        ArrayDeque<Sample> samples = history.computeIfAbsent(id, key -> new ArrayDeque<>());
        Sample last = samples.peekLast();
        if (teleported || last != null
                && distance(last.pos(), pos) > TELEPORT + TELEPORT_SPEED * Math.max(0L, nowNanos - last.at()) / 1e9f)
            samples.clear();
        if (last == null || nowNanos > last.at() || samples.isEmpty()) samples.addLast(new Sample(nowNanos, pos.clone(), rot.clone()));
        while (samples.size() > KEEP) samples.pollFirst();
        return at(samples, due);
    }

    /** Forgets every body not in {@code alive}. */
    public void retain(Set<Long> alive) {
        history.keySet().retainAll(alive);
    }

    public void clear() {
        history.clear();
        due = Long.MIN_VALUE;
    }

    private static float[] at(ArrayDeque<Sample> samples, long when) {
        Sample before = null, after = null;
        for (Iterator<Sample> it = samples.iterator(); it.hasNext(); ) {
            Sample sample = it.next();
            if (sample.at() <= when) before = sample;
            else { after = sample; break; }
        }
        if (before == null) before = after;
        if (after == null || after == before) return pack(before.pos(), before.rot());
        float t = (float) ((when - before.at()) / (double) (after.at() - before.at()));
        float[] pos = {
            before.pos()[0] + (after.pos()[0] - before.pos()[0]) * t,
            before.pos()[1] + (after.pos()[1] - before.pos()[1]) * t,
            before.pos()[2] + (after.pos()[2] - before.pos()[2]) * t};
        return pack(pos, nlerp(before.rot(), after.rot(), t));
    }

    private static float[] pack(float[] pos, float[] rot) {
        return new float[]{pos[0], pos[1], pos[2], rot[0], rot[1], rot[2], rot[3]};
    }

    // between two pulls a few ms apart the turn is tiny, nlerp is exact enough there
    private static float[] nlerp(float[] a, float[] b, float t) {
        float sign = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3] < 0f ? -1f : 1f;
        float x = a[0] + (sign * b[0] - a[0]) * t, y = a[1] + (sign * b[1] - a[1]) * t;
        float z = a[2] + (sign * b[2] - a[2]) * t, w = a[3] + (sign * b[3] - a[3]) * t;
        float len = (float) Math.sqrt(x * x + y * y + z * z + w * w);
        if (!(len > 1e-9f)) return b.clone();
        return new float[]{x / len, y / len, z / len, w / len};
    }

    private static float distance(float[] a, float[] b) {
        float dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
