package com.koper.koper_lib.physics.carry;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KhysCarryZoneTest {

    // an L of blocks: a 6-long arm along x and a 6-long arm along z, centres on half blocks
    private static float[] lShape() {
        float[] o = new float[11 * 3];
        int i = 0;
        for (int x = 0; x < 6; x++) { o[i++] = x + 0.5f; o[i++] = 0.5f; o[i++] = 0.5f; }
        for (int z = 1; z < 6; z++) { o[i++] = 0.5f; o[i++] = 0.5f; o[i++] = z + 0.5f; }
        return o;
    }

    @Test void coversTheDeckAndTheAirAboveIt() {
        var zone = KhysCarryZone.of(lShape());
        assertTrue(zone.contains(3.0, 0.5, 0.5), "a block of the body");
        assertTrue(zone.contains(3.0, 2.0, 0.5), "standing on the deck");
        assertTrue(zone.contains(3.0, 5.5, 0.5), "a jump above the deck");
        assertFalse(zone.contains(3.0, 8.5, 0.5), "far above the deck");
    }

    @Test void followsTheShapeInsteadOfABox() {
        var zone = KhysCarryZone.of(lShape());
        assertFalse(zone.contains(9.0, 1.0, 9.0), "the empty corner of the L is not the body's space");
        assertTrue(zone.contains(-1.5, 1.0, 3.0), "beside an arm is");
        assertFalse(zone.contains(-6.0, 1.0, 3.0), "well beside an arm is not");
    }

    @Test void sameOffsetsSameZoneNewOffsetsNewZone() {
        float[] o = lShape();
        assertSame(KhysCarryZone.of(o), KhysCarryZone.of(o));
        assertNotSame(KhysCarryZone.of(o), KhysCarryZone.of(o.clone()));
    }

    @Test void offCentreOriginAndNegativeCoordinates() {
        // body origin a third of a block off the block grid, blocks on the negative side
        float[] o = {-3.17f, -0.17f, -5.17f, -2.17f, -0.17f, -5.17f};
        var zone = KhysCarryZone.of(o);
        assertTrue(zone.contains(-3.0, 1.5, -5.0));
        assertFalse(zone.contains(-3.0, 1.5, 5.0));
        assertFalse(zone.contains(Double.NaN, 0, 0));
    }
}
