package com.koper.koper_lib.physics.body;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KhysPendingPoseTest {

    private static final float[] IDENTITY = {0, 0, 0, 1};

    @Test
    void aSnapshotFromBeforeAFarTeleportIsStale() {
        var pending = new KhysPendingPose(new float[]{160, 64, 0}, IDENTITY, 100);
        assertTrue(pending.isStale(new float[]{0, 64, 0}, 101),
            "the old pose 160 blocks back must not be read as the body jumping home");
    }

    @Test
    void aSnapshotThatReachedTheTeleportEndsIt() {
        var pending = new KhysPendingPose(new float[]{160, 64, 0}, IDENTITY, 100);
        assertFalse(pending.isStale(new float[]{160.1f, 63.9f, 0}, 101));
        assertTrue(pending.arrived(new float[]{161.5f, 64, 0}));
    }

    @Test
    void aTeleportThatNeverShowsUpStopsOverridingSnapshots() {
        var pending = new KhysPendingPose(new float[]{160, 64, 0}, IDENTITY, 100);
        assertTrue(pending.isStale(new float[]{0, 64, 0}, 100 + KhysPendingPose.MAX_TICKS));
        assertFalse(pending.isStale(new float[]{0, 64, 0}, 101 + KhysPendingPose.MAX_TICKS));
    }

    @Test
    void theRequestedPoseCannotBeChangedFromOutside() {
        float[] pos = {1, 2, 3};
        var pending = new KhysPendingPose(pos, IDENTITY, 0);
        pos[0] = 99;
        pending.pos()[1] = 99;
        assertArrayEquals(new float[]{1, 2, 3}, pending.pos());
    }

    @Test
    void forgettingABodyDropsItsPendingPose() {
        var ledger = new KhysBodyLedger();
        ledger.pendingPose.put(7, new KhysPendingPose(new float[]{1, 2, 3}, IDENTITY, 0));
        ledger.forget(7);
        assertNull(ledger.pendingPose.get(7));
    }
}
