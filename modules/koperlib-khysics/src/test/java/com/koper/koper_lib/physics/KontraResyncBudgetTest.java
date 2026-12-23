package com.koper.koper_lib.physics;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class KontraResyncBudgetTest {
    @Test
    void budgetCapsAPlayerPerWindowAndRefills() {
        UUID player = UUID.randomUUID(), other = UUID.randomUUID();
        long t = 1_000_000;
        int granted = 0;
        for (int i = 0; i < 100; i++) if (KoperPhys.resyncBudget(player, t + i % 10)) granted++;
        assertEquals(32, granted, "one window, one budget");
        assertTrue(KoperPhys.resyncBudget(other, t), "players don't share a budget");
        assertFalse(KoperPhys.resyncBudget(player, t + 39));
        assertTrue(KoperPhys.resyncBudget(player, t + 40), "next window refills");
    }
}
