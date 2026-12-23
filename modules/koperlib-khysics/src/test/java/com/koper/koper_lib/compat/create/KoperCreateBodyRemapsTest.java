package com.koper.koper_lib.compat.create;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class KoperCreateBodyRemapsTest {
    @Test void restoredBodiesMayReuseAnotherOldId() {
        var remaps = new KoperCreateBodyRemaps();
        remaps.remember(2, 1);
        remaps.remember(3, 2);
        assertEquals(1, remaps.resolve(2, 0).body());
        assertEquals(2, remaps.resolve(3, 0).body());
    }

    @Test void resolvedParentIsNotMappedAgain() {
        var remaps = new KoperCreateBodyRemaps();
        remaps.remember(2, 1);
        remaps.remember(3, 2);
        var bound = remaps.resolve(3, 0);
        assertEquals(2, remaps.resolve(bound.body(), bound.revision()).body());
    }

    @Test void newlyBoundBodyIgnoresHistoricalAliases() {
        var remaps = new KoperCreateBodyRemaps();
        remaps.remember(2, 1);
        remaps.remember(3, 2);
        assertEquals(2, remaps.resolve(2, remaps.revision()).body());
    }

    @Test void laterTransfersStillCompose() {
        var remaps = new KoperCreateBodyRemaps();
        remaps.remember(2, 1);
        remaps.remember(3, 2);
        long savedRevision = remaps.revision();
        remaps.remember(2, 7);
        remaps.remember(7, 9);
        assertEquals(9, remaps.resolve(2, savedRevision).body());
        assertEquals(9, remaps.resolve(3, 0).body());
    }

    @Test void stoppingServerEndsItsAliases() {
        var remaps = new KoperCreateBodyRemaps();
        remaps.remember(2, 1);
        remaps.clear();
        assertEquals(2, remaps.resolve(2, 0).body());
    }
    @Test void lateLoadedOldParentKeepsItsOwnRestoreMapping() {
        var remaps = new KoperCreateBodyRemaps();
        remaps.remember(2, 1);
        remaps.remember(3, 2);
        remaps.remember(2, 7);
        assertEquals(1, remaps.resolve(2, 0).body());
        assertEquals(7, remaps.resolve(3, 0).body());
    }

    @Test void unloadedChildCanFollowManyTransfersBeforeItsNextTick() {
        var remaps = new KoperCreateBodyRemaps();
        for (long body = 1; body < 25; body++) remaps.remember(body, body + 1);
        assertEquals(25, remaps.resolve(1, 0).body());
    }

    @Test void sameSessionReloadRetainsItsResolvedGeneration() {
        var remaps = new KoperCreateBodyRemaps();
        remaps.remember(2, 1);
        remaps.remember(3, 2);
        var bound = remaps.resolve(3, 0);
        long restored = remaps.restoredRevision(remaps.session(), bound.revision());
        assertEquals(2, remaps.resolve(bound.body(), restored).body());
        remaps.remember(2, 7);
        assertEquals(7, remaps.resolve(bound.body(), restored).body());
    }

    @Test void anotherProcessMustApplyItsNewRestoreMappings() {
        var old = new KoperCreateBodyRemaps();
        old.remember(2, 1);
        old.remember(3, 2);
        var fresh = new KoperCreateBodyRemaps();
        fresh.remember(2, 9);
        assertEquals(9, fresh.resolve(2, fresh.restoredRevision(old.session(), old.revision())).body());
        assertEquals(9, fresh.resolve(2, fresh.restoredRevision(null, old.revision())).body());
    }

    @Test void reopeningServerInSameProcessAppliesOnlyNewAliases() {
        var remaps = new KoperCreateBodyRemaps();
        remaps.remember(2, 1);
        remaps.remember(3, 2);
        var bound = remaps.resolve(3, 0);
        remaps.clear();
        remaps.remember(2, 8);
        assertEquals(8, remaps.resolve(2, remaps.restoredRevision(remaps.session(), bound.revision())).body());
    }

}
