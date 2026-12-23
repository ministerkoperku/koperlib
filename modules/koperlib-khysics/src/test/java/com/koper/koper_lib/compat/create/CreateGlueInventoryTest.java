package com.koper.koper_lib.compat.create;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CreateGlueInventoryTest {
    @Test void selectedSlotIsPrioritizedAndCountedOnce() {
        assertArrayEquals(new int[]{1, 2, 0}, CreateGlueInventory.plan(3, 1, new int[]{1, 2, 5}));
        assertNull(CreateGlueInventory.plan(4, 1, new int[]{1, 2, 0}));
    }

    @Test void failedPreviewDoesNotProduceAPartialConsumptionPlan() {
        int[] available = {1, 2, 0};
        assertNull(CreateGlueInventory.plan(4, 0, available));
        assertArrayEquals(new int[]{1, 2, 0}, available);
        assertArrayEquals(new int[]{1, 1, 0}, CreateGlueInventory.plan(2, 0, available));
    }

    @Test void emptyAndInvalidRequestsAreExplicit() {
        assertArrayEquals(new int[]{0, 0}, CreateGlueInventory.plan(0, 0, new int[]{3, 4}));
        assertNull(CreateGlueInventory.plan(-1, 0, new int[]{3, 4}));
        assertNull(CreateGlueInventory.plan(1, 0, new int[]{0, 0}));
    }
}
