package com.koper.koper_lib.physics.weight;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KhysWeightTooltipTest {

    @Test
    void weightWordsFollowTheMass() {
        assertEquals("very light", KhysWeightTooltip.weightWord(0.05f));
        assertEquals("light", KhysWeightTooltip.weightWord(0.53f));
        assertEquals("medium", KhysWeightTooltip.weightWord(3.0f));
        assertEquals("heavy", KhysWeightTooltip.weightWord(10.0f));
        assertEquals("very heavy", KhysWeightTooltip.weightWord(40.0f));
    }

    @Test
    void waterWordComparesDisplacedWaterWithTheMass() {
        // scrap wood: mass 3, density 0.6
        assertTrue(KhysWeightTooltip.waterWord(3.0f, 5.0f).contains("floats"));
        assertTrue(KhysWeightTooltip.waterWord(3.0f, 5.0f).contains("2.00"));
        // an engine: mass 40, metal
        assertTrue(KhysWeightTooltip.waterWord(40.0f, 5.13f).contains("sinks"));
        assertTrue(KhysWeightTooltip.waterWord(1.0f, 1.0f).contains("neutral"));
    }
}
