package com.koper.koper_lib.kender;

import com.koper.koper_lib.network.KontraStandersPayload;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;
import java.util.function.IntConsumer;

/** Entities a body carries, by their position in the body's frame, as the server last sent them. */
final class KenderStanders {
    record Sample(long body, Vec3 local, double stepPerTick) {}
    private record Entry(long body, Vec3 start, Vec3 target, double step, long received) {
        Vec3 at(long now) {
            double elapsed = Math.max(0L, now - received);
            double alpha = -Math.expm1(-SMOOTH_RATE * elapsed);
            return start.lerp(target, alpha);
        }
    }
    private final Map<Integer, Entry> entries = new HashMap<>();
    // the server sends every carried entity every tick; this long without one is a lost link, not a pause
    static final long STALE_NANOS = 500_000_000L;
    // Preserve the old response at 60 FPS, independent of FPS and extra render passes.
    private static final double SMOOTH_RATE = -Math.log(.65) * 60 / 1_000_000_000;

    /** Applies one payload; body 0 releases the listed entities, each released id goes to {@code released}. */
    void accept(KontraStandersPayload payload, long now, IntConsumer released) {
        if (payload.body() == 0L) {
            for (int id : payload.entities()) if (entries.remove(id) != null) released.accept(id);
            return;
        }
        float[] local = payload.locals();
        for (int i = 0; i < payload.entities().length; i++) {
            int id = payload.entities()[i];
            Entry previous = entries.get(id);
            Vec3 target = new Vec3(local[i*3], local[i*3+1], local[i*3+2]);
            // an expired entry is no start point: a reappearing entity would glide over from its old spot
            boolean same = previous != null && previous.body() == payload.body() && now - previous.received() <= STALE_NANOS;
            Vec3 start = same ? previous.at(now) : target;
            double step = same ? target.distanceTo(previous.target()) : 0.0;
            entries.put(id, new Entry(payload.body(), start, target, step, now));
        }
    }

    Sample sample(int entity, long now) {
        Entry s = entries.get(entity);
        if (s == null || now - s.received() > STALE_NANOS) return null;
        return new Sample(s.body(), s.at(now), s.step());
    }

    /** Drops entries older than {@link #STALE_NANOS}, each dropped id goes to {@code released}. */
    void expire(long now, IntConsumer released) {
        var it = entries.entrySet().iterator();
        while (it.hasNext()) {
            var e = it.next();
            if (now - e.getValue().received() > STALE_NANOS) { it.remove(); released.accept(e.getKey()); }
        }
    }

    Iterable<Integer> ids() { return entries.keySet(); }
    void removeBody(long body, IntConsumer released) {
        var it = entries.entrySet().iterator();
        while (it.hasNext()) {
            var e = it.next();
            if (e.getValue().body() == body) { it.remove(); released.accept(e.getKey()); }
        }
    }
    void clear() { entries.clear(); }
}
