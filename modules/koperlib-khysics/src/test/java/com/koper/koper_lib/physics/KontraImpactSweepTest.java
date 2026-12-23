package com.koper.koper_lib.physics;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KontraImpactSweepTest {
    // a 5 block bar along x, spinning about y at 50 rad/s: 2.5 rad in one tick
    private static final List<AABB> BAR = List.of(new AABB(-2.5, -0.5, -0.5, 2.5, 0.5, 0.5));
    private static final float[] ORIGIN = {0, 0, 0};
    private static final Vector3f UP = new Vector3f(0, 1, 0);
    private static final float TURN = 2.5f;

    private static boolean hit(double z) {
        Quaternionf start = new Quaternionf(), end = new Quaternionf().rotationAxis(TURN, UP);
        return KontraImpact.sweptEntry(new Vec3(0, 0, z), 0.3, 0.9, ORIGIN, start, ORIGIN, end, UP, TURN, path -> BAR);
    }

    @Test
    void aSpinningBarMissesAnEntityBeyondItsReach() {
        // the chord between the two hull-frame positions of a point 4 blocks out passes 1.3 blocks
        // from the centre, inside the bar; the arc it really sweeps stays 4 blocks out
        assertFalse(hit(4.0));
    }

    @Test
    void aSpinningBarHitsAnEntityItSweepsOver() {
        assertTrue(hit(2.0));
    }

    @Test
    void aStillHullNeverHitsWhatAlreadyStandsInIt() {
        Quaternionf still = new Quaternionf();
        assertFalse(KontraImpact.sweptEntry(new Vec3(0, 0, 0.2), 0.3, 0.9, ORIGIN, still, ORIGIN, still, null, 0f, path -> BAR));
    }

    @Test
    void aRotatedBlockSlidingPastAnEntityDoesNotHitIt() {
        var turned = new Quaternionf().rotationY((float) (Math.PI / 4));
        var block = new AABB(-0.5, -0.5, -0.5, 0.5, 0.5, 0.5);
        // The block's world max X is 0.707 throughout, the entity's min X is 0.85.
        assertFalse(KontraImpact.sweptEntry(new Vec3(1.15, 0, 0), 0.3, 0.9,
            new float[]{0, 0, 0.45f}, turned, ORIGIN, turned, null, 0f, path -> List.of(block)));
    }
}
