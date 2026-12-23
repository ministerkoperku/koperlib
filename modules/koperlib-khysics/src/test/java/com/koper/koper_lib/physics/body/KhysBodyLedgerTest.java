package com.koper.koper_lib.physics.body;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KhysBodyLedgerTest {

    @Test
    void forgetDropsEveryRememberedValue() {
        var ledger = new KhysBodyLedger();
        ledger.pos.put(7, new float[]{1, 2, 3});
        ledger.rot.put(7, new float[]{0, 0, 0, 1});
        ledger.prevPos.put(7, new float[]{1, 2, 3});
        ledger.prevRot.put(7, new float[]{0, 0, 0, 1});
        ledger.lastDelta.put(7, new float[]{0, 0, 0});
        ledger.lastPreviousRot.put(7, new float[]{0, 0, 0, 1});
        ledger.saveTransform.put(7, new float[7]);
        ledger.sleepAllowed.put(7, true);
        ledger.selfRightTick.put(7, 40L);
        ledger.settled.put(7, true);

        ledger.forget(7);

        assertFalse(ledger.knows(7));
        assertNull(ledger.pos.get(7));
        assertNull(ledger.lastPreviousRot.get(7));
        assertFalse(ledger.settled.has(7));
        assertEquals(-1L, ledger.selfRightTick.getOrDefault(7, -1L));
    }

    @Test
    void aBodyWithAReusedIdStartsClean() {
        var ledger = new KhysBodyLedger();
        ledger.lastPreviousRot.put(3, new float[]{0, 1, 0, 0});
        ledger.settled.put(3, true);
        ledger.clear();

        ledger.pos.put(3, new float[]{0, 64, 0});

        assertNull(ledger.lastPreviousRot.get(3));
        assertFalse(ledger.settled.has(3));
    }

    @Test
    void removingOneValueKeepsTheOthers() {
        var ledger = new KhysBodyLedger();
        ledger.pos.put(1, new float[]{1, 1, 1});
        ledger.saveTransform.put(1, new float[7]);
        ledger.saveTransform.remove(1);
        assertNull(ledger.saveTransform.get(1));
        assertArrayEquals(new float[]{1, 1, 1}, ledger.pos.get(1));
    }

    @Test
    void bodiesAreIndependent() {
        var ledger = new KhysBodyLedger();
        ledger.pos.put(1, new float[]{1, 0, 0});
        ledger.pos.put(2, new float[]{2, 0, 0});
        ledger.forget(1);
        assertArrayEquals(new float[]{2, 0, 0}, ledger.pos.get(2));
        assertEquals(1, ledger.size());
    }

    @Test
    void nullValuesAreRejectedLikeTheOldMaps() {
        var ledger = new KhysBodyLedger();
        assertThrows(IllegalArgumentException.class, () -> ledger.pos.put(1, null));
    }
}
