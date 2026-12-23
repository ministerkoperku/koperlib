package com.koper.koper_lib.physics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KontraImpactBalanceTest {
    @Test
    void moderateImpactsDoNotTakeMostOfAnUnarmoredHealthBar() {
        assertEquals(0f, KontraImpactBalance.damage(6, 6, .6f));
        assertEquals(2.1f, KontraImpactBalance.damage(20, 6, .6f), .0001f);
        assertEquals(5.1f, KontraImpactBalance.damage(40, 6, .6f), .0001f);
        assertEquals(1.05f, KontraImpactBalance.damage(20, 6, .3f), .0001f);
    }

    @Test
    void armorRaisesTheThresholdAndShortensSurvivingRagdolls() {
        assertEquals(60, KontraImpactBalance.ragdoll(20, 8, 0).minTicks());
        assertEquals(0, KontraImpactBalance.ragdoll(20, 8, 4).minTicks());
        assertEquals(60, KontraImpactBalance.ragdoll(30, 8, 4).minTicks());
        assertEquals(50, KontraImpactBalance.ragdoll(40, 8, 8).minTicks());
    }

    @Test
    void aFullMaxSetStopsOrdinaryRagdollsButAllowsBriefExtremeOnes() {
        assertEquals(0, KontraImpactBalance.ragdoll(63.99, 8, 16).minTicks());
        var extreme = KontraImpactBalance.ragdoll(64, 8, 16);
        assertEquals(4, extreme.minTicks());
        assertEquals(8, extreme.maxTicks());
        assertEquals(extreme, KontraImpactBalance.ragdoll(200, 8, 16));
        assertEquals(8, KontraImpactBalance.ragdoll(200, 8, 100).maxTicks());
    }

    @Test
    void protectionNeverLowersACustomHighRagdollThreshold() {
        assertEquals(0, KontraImpactBalance.ragdoll(90, 100, 16).minTicks());
        assertEquals(4, KontraImpactBalance.ragdoll(100, 100, 16).minTicks());
    }

    @Test
    void aShortRagdollDeadlineDoesNotWaitForTheBodyToStop() {
        assertFalse(KontraRagdoll.shouldStand(7, 4, 8, false));
        assertTrue(KontraRagdoll.shouldStand(8, 4, 8, false));
        assertTrue(KontraRagdoll.shouldStand(4, 4, 8, true));
        assertFalse(KontraRagdoll.shouldStand(3, 4, 8, true));
        assertFalse(KontraRagdoll.shouldStand(29, 10, 0, false));
        assertTrue(KontraRagdoll.shouldStand(30, 10, 0, false));
    }
}
