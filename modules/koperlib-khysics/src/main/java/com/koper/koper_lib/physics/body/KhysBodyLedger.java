package com.koper.koper_lib.physics.body;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Everything the server remembers about a live body besides its blocks, in one record per body.
 *
 * <p>Before this the pose, the previous pose, the carry delta, the save transform, the sleep state,
 * the self-right cooldown and the settle diagnostic were ten maps keyed by the same id. Each removal
 * path cleared its own subset: destroy never cleared the settle flag and shutdown never cleared the
 * previous rotation, so a later body with the same id inherited them. {@link #forget} drops the
 * whole record at once.
 */
public final class KhysBodyLedger {

    private static final class Body {
        volatile float[] pos, rot, prevPos, prevRot, lastDelta, lastPreviousRot, saveTransform;
        volatile Boolean sleepAllowed;
        volatile Long selfRightTick;
        volatile Boolean settled;
        volatile KhysPendingPose pendingPose;
    }

    /** One remembered value of every body. Writing creates the body's record when it is missing. */
    public final class Field<T> {
        private final Function<Body, T> read;
        private final BiConsumer<Body, T> write;

        private Field(Function<Body, T> read, BiConsumer<Body, T> write) {
            this.read = read;
            this.write = write;
        }

        public T get(long id) {
            Body body = bodies.get(id);
            return body == null ? null : read.apply(body);
        }

        public T getOrDefault(long id, T fallback) {
            T value = get(id);
            return value == null ? fallback : value;
        }

        public boolean has(long id) {
            return get(id) != null;
        }

        public void put(long id, T value) {
            if (value == null) throw new IllegalArgumentException("null body value for " + id + "; use remove");
            write.accept(bodies.computeIfAbsent(id, ignored -> new Body()), value);
        }

        public void remove(long id) {
            Body body = bodies.get(id);
            if (body != null) write.accept(body, null);
        }
    }

    private final Map<Long, Body> bodies = new ConcurrentHashMap<>();

    /** Origin from the latest native snapshot. */
    public final Field<float[]> pos = new Field<>(b -> b.pos, (b, v) -> b.pos = v);
    /** Rotation quaternion (x, y, z, w) from the latest native snapshot. */
    public final Field<float[]> rot = new Field<>(b -> b.rot, (b, v) -> b.rot = v);
    /** Pose at the previous server tick, for the carry delta. */
    public final Field<float[]> prevPos = new Field<>(b -> b.prevPos, (b, v) -> b.prevPos = v);
    public final Field<float[]> prevRot = new Field<>(b -> b.prevRot, (b, v) -> b.prevRot = v);
    /** Origin movement over the last tick. */
    public final Field<float[]> lastDelta = new Field<>(b -> b.lastDelta, (b, v) -> b.lastDelta = v);
    /** Rotation one tick before {@link #rot}, for the spin part of the carry. */
    public final Field<float[]> lastPreviousRot = new Field<>(b -> b.lastPreviousRot, (b, v) -> b.lastPreviousRot = v);
    /** Settled transform written to saves instead of a jittering live pose. */
    public final Field<float[]> saveTransform = new Field<>(b -> b.saveTransform, (b, v) -> b.saveTransform = v);
    /** Last sleep permission sent to the native world. */
    public final Field<Boolean> sleepAllowed = new Field<>(b -> b.sleepAllowed, (b, v) -> b.sleepAllowed = v);
    /** Server tick of the last self-right. */
    public final Field<Long> selfRightTick = new Field<>(b -> b.selfRightTick, (b, v) -> b.selfRightTick = v);
    /** The settle diagnostic already reported this body. */
    public final Field<Boolean> settled = new Field<>(b -> b.settled, (b, v) -> b.settled = v);
    /** Pose sent to the native world that no snapshot has shown yet. */
    public final Field<KhysPendingPose> pendingPose = new Field<>(b -> b.pendingPose, (b, v) -> b.pendingPose = v);

    public boolean knows(long id) {
        return bodies.containsKey(id);
    }

    /** Forgets everything about the body. */
    public void forget(long id) {
        bodies.remove(id);
    }

    public void clear() {
        bodies.clear();
    }

    public int size() {
        return bodies.size();
    }
}
