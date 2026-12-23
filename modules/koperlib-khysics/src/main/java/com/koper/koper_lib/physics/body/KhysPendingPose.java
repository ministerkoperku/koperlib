package com.koper.koper_lib.physics.body;

/** A pose sent with setTransform; snapshots that have not reached it yet are stale. */
public final class KhysPendingPose {

    public static final double ARRIVED_BLOCKS = 2.0;
    public static final long MAX_TICKS = 40L;

    private final float[] pos;
    private final float[] rot;
    private final long tick;

    public KhysPendingPose(float[] pos, float[] rot, long tick) {
        this.pos = pos.clone();
        this.rot = rot.clone();
        this.tick = tick;
    }

    public float[] pos() { return pos.clone(); }
    public float[] rot() { return rot.clone(); }

    public boolean arrived(float[] snapshotPos) {
        double dx = snapshotPos[0] - pos[0], dy = snapshotPos[1] - pos[1], dz = snapshotPos[2] - pos[2];
        return dx * dx + dy * dy + dz * dz <= ARRIVED_BLOCKS * ARRIVED_BLOCKS;
    }

    public boolean expired(long now) {
        return now - tick > MAX_TICKS;
    }

    public boolean isStale(float[] snapshotPos, long now) {
        return !arrived(snapshotPos) && !expired(now);
    }
}
