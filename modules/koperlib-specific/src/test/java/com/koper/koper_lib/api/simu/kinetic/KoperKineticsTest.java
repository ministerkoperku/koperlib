package com.koper.koper_lib.api.simu.kinetic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KoperKineticsTest {
    @Test
    void gearTrainCarriesSpeedThroughRatios() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.source("motor", 16, 256);
        k.link("motor", "shaft", 1);
        k.link("shaft", "gear", -1);      // meshing flips direction
        k.link("gear", "fast", 2);        // 1:2 up
        assertEquals(16, k.speed("shaft"), 1e-9);
        assertEquals(-16, k.speed("gear"), 1e-9);
        assertEquals(-32, k.speed("fast"), 1e-9);
        assertEquals(KoperKinetics.State.TURNING, k.status("fast").state());
    }

    @Test
    void linkDirectionDoesNotMatter() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.link("out", "motor", 0.5);      // speed(motor) = speed(out) * 0.5
        k.source("motor", 8, 100);
        assertEquals(16, k.speed("out"), 1e-9);
    }

    @Test
    void nothingTurnsWithoutASource() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.link("a", "b", 1);
        assertEquals(0, k.speed("a"));
        assertEquals(KoperKinetics.State.UNPOWERED, k.status("b").state());
        assertEquals(KoperKinetics.State.UNPOWERED, k.status("never-added").state());
    }

    @Test
    void disagreeingSourcesStopTheWholeNetwork() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.source("m1", 16, 100);
        k.source("m2", 32, 100);
        k.link("m1", "s", 1);
        k.link("s", "m2", 1);
        assertEquals(KoperKinetics.State.CONFLICT, k.status("s").state());
        assertEquals(0, k.speed("m1"));
        k.source("m2", 16, 100);           // now they agree
        assertEquals(KoperKinetics.State.TURNING, k.status("s").state());
        assertEquals(200, k.status("s").capacity(), 1e-9);
    }

    @Test
    void gearLoopThatCannotAgreeIsAConflict() {
        // three meshing gears in a triangle: each flips, so the loop contradicts itself
        KoperKinetics<String> k = new KoperKinetics<>();
        k.source("a", 4, 100);
        k.link("a", "b", -1);
        k.link("b", "c", -1);
        k.link("c", "a", -1);
        assertEquals(KoperKinetics.State.CONFLICT, k.status("a").state());
        k.unlink("c", "a");
        assertEquals(KoperKinetics.State.TURNING, k.status("c").state());
        assertEquals(4, k.speed("c"), 1e-9);
    }

    @Test
    void loadAboveCapacityOverstressesAndScalesWithSpeed() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.source("motor", 16, 64);
        k.link("motor", "saw", 1);
        k.load("saw", 4);                  // 4 * 16 = 64, exactly fits
        assertEquals(KoperKinetics.State.TURNING, k.status("saw").state());
        assertEquals(64, k.status("saw").stress(), 1e-9);
        k.source("motor", 32, 64);         // faster -> 128 stress
        assertEquals(KoperKinetics.State.OVERSTRESSED, k.status("saw").state());
        assertEquals(0, k.speed("saw"));
    }

    @Test
    void separateNetworksAreSolvedIndependently() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.source("m1", 8, 10);
        k.link("m1", "x", 1);
        k.source("m2", 8, 1);
        k.link("m2", "y", 1);
        k.load("y", 100);
        assertEquals(KoperKinetics.State.TURNING, k.status("x").state());
        assertEquals(KoperKinetics.State.OVERSTRESSED, k.status("y").state());
        assertNotEquals(k.status("x").network(), k.status("y").network());
    }

    @Test
    void removingANodeSplitsTheNetwork() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.source("motor", 8, 100);
        k.link("motor", "mid", 1);
        k.link("mid", "end", 1);
        assertEquals(8, k.speed("end"), 1e-9);
        k.remove("mid");
        assertEquals(0, k.speed("end"));
        assertEquals(8, k.speed("motor"), 1e-9);
        assertEquals(2, k.size());
    }

    @Test
    void gearingPastMaxSpeedIsRefused() {
        KoperKinetics<String> k = new KoperKinetics<String>().maxSpeed(64);
        k.source("motor", 32, 100);
        k.link("motor", "fast", 4);        // 128 > 64
        assertEquals(KoperKinetics.State.CONFLICT, k.status("fast").state());
    }

    @Test
    void zeroSpeedSourceHoldsStillAndZeroRatioIsRefused() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.source("brake", 0, 100);
        k.link("brake", "s", 1);
        assertEquals(KoperKinetics.State.UNPOWERED, k.status("s").state());
        assertThrows(IllegalArgumentException.class, () -> k.link("a", "b", 0));
    }

    @Test
    void anEditLeavesOtherNetworksAlone() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.source("m1", 8, 100);  k.link("m1", "s1", 1);
        k.source("m2", 4, 100);  k.link("m2", "s2", -1);
        int other = k.status("s2").network();
        int before = k.status("s1").network();
        k.source("m1", 16, 100);
        assertEquals(16, k.speed("s1"), 1e-9);
        assertNotEquals(before, k.status("s1").network());
        assertEquals(other, k.status("s2").network(), "untouched network was solved again");
        assertEquals(-4, k.speed("s2"), 1e-9);
    }

    @Test
    void removingTheMiddleSplitsTheNetwork() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.source("m", 8, 100);
        k.link("m", "mid", 1);
        k.link("mid", "far", 1);
        k.source("far2", 8, 100);
        k.link("far", "far2", -1);       // disagrees with m through mid: one conflicted network
        assertEquals(KoperKinetics.State.CONFLICT, k.status("m").state());
        k.remove("mid");
        assertEquals(KoperKinetics.State.TURNING, k.status("m").state());
        assertEquals(KoperKinetics.State.TURNING, k.status("far").state());
        assertEquals(-8, k.speed("far"), 1e-9);
        assertNotEquals(k.status("m").network(), k.status("far").network());
        assertEquals(KoperKinetics.State.UNPOWERED, k.status("mid").state());
    }

    @Test
    void unlinkSplitsAndRelinkJoins() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.source("m", 8, 100);
        k.link("m", "a", 1);
        k.load("a", 1);
        k.unlink("m", "a");
        assertEquals(KoperKinetics.State.UNPOWERED, k.status("a").state());
        assertEquals(KoperKinetics.State.TURNING, k.status("m").state());
        k.link("a", "m", 1);
        assertEquals(8, k.speed("a"), 1e-9);
        assertEquals(8, k.status("m").stress(), 1e-9);
    }

    @Test
    void nanInputsDoNotMakeAnOverloadTurn() {
        KoperKinetics<String> k = new KoperKinetics<>();
        k.source("m", 8, Double.NaN);       // no capacity at all
        k.link("m", "saw", 1);
        k.load("saw", 1);
        assertEquals(KoperKinetics.State.OVERSTRESSED, k.status("saw").state());
        k.source("m", Double.NaN, 100);     // a NaN speed holds still instead of vanishing as a source
        assertEquals(KoperKinetics.State.UNPOWERED, k.status("saw").state());
        k.source("m", 8, 100);
        k.load("saw", Double.NaN);
        assertEquals(KoperKinetics.State.TURNING, k.status("saw").state());
        assertEquals(0, k.status("saw").stress(), 1e-12);
    }
}
