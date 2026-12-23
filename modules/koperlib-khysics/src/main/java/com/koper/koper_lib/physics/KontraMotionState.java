package com.koper.koper_lib.physics;

import net.minecraft.world.phys.Vec3;

public final class KontraMotionState {
    public final long body, epoch;
    public final String dimension;
    private Vec3 anchor;
    private long sequence, lastTick = Long.MIN_VALUE;
    private Vec3 tickStart;
    private double tickBudget;
    public KontraMotionState(long body, String dimension, long epoch, Vec3 anchor) {
        this.body = body; this.dimension = dimension; this.epoch = epoch; this.anchor = anchor;
    }
    public boolean accept(long body, String dimension, long epoch, long sequence, long tick, Vec3 proposed) {
        if (body != this.body || !this.dimension.equals(dimension) || epoch != this.epoch
                || sequence <= this.sequence || tick < lastTick || !KontraFrame.finite(proposed)) return false;
        // the first report of a session is where the client stands; the server's own start spot is ticks old
        // on a moving body, so only the steps after it are held to the walking budget
        boolean first = lastTick == Long.MIN_VALUE;
        // two reports can land in one server tick (network bunching, more of it while jumping); vanilla takes
        // them, rejecting the second sent a correction. all reports of one tick share that tick's budget,
        // measured from where the player stood when the tick began, so a flood does not walk faster
        if (first || tick > lastTick) {
            long elapsed = first ? 1 : Math.min(4, tick - lastTick);
            // a first report far from the server's stale spot starts the budget from the client's spot
            tickStart = first && proposed.distanceToSqr(anchor) > 2.25 ? proposed : anchor;
            tickBudget = 1.5 * elapsed;
        }
        if (!first && proposed.distanceToSqr(tickStart) > tickBudget * tickBudget) return false;
        this.sequence = sequence; lastTick = tick;
        return true;
    }
    public Vec3 anchor() { return anchor; }
    public boolean started() { return lastTick != Long.MIN_VALUE; }
    public long sequence() { return sequence; }
    public void solved(Vec3 anchor) {
        if (!KontraFrame.finite(anchor)) throw new IllegalArgumentException("invalid local anchor");
        this.anchor = anchor;
    }
}
