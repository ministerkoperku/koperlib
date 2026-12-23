package com.koper.koper_lib.api.simu.pipe;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KoperPipesTest {
    @Test
    void tankDrainsDownAPipeRunIntoALowerTank() {
        KoperPipes<String> p = new KoperPipes<String>().headPerBlock(0.05);
        p.tank("top", 10, 8000);
        for (int y = 9; y >= 1; y--) p.pipe("pipe" + y, y);
        p.tank("bottom", 0, 8000);
        p.connect("top", "pipe9");
        for (int y = 9; y > 1; y--) p.connect("pipe" + y, "pipe" + (y - 1));
        p.connect("pipe1", "bottom");
        p.setAmount("top", 8000);
        for (int t = 0; t < 4000; t++) p.tick();
        double total = p.amount("top") + p.amount("bottom");
        for (int y = 1; y <= 9; y++) total += p.amount("pipe" + y);
        assertEquals(8000, total, 1e-6);
        assertTrue(p.amount("bottom") > p.amount("top"), "should collect at the bottom");
    }

    // tank, a pipe on it, a tank on the pipe: water poured in below must stay below
    @Test
    void waterDoesNotClimbIntoATankAbove() {
        KoperPipes<String> p = new KoperPipes<String>().headPerBlock(0.05);
        p.tank("bottom", 0, 16000);
        p.pipe("pipe", 1, 100, KoperPipes.DEFAULT_BURST);
        p.tank("top", 2, 16000);
        p.connect("bottom", "pipe");
        p.connect("pipe", "top");
        for (double fill : new double[]{0.25, 0.5, 1.0}) {
            p.setAmount("bottom", 16000 * fill);
            for (int t = 0; t < 2000; t++) p.tick();
            assertEquals(0, p.amount("top"), 1e-6, "fill " + fill);
            // brim full it may wet the pipe's floor, never more than that
            assertEquals(0, p.amount("pipe"), fill < 1 ? 1e-6 : 50, "fill " + fill);
        }
    }

    // the other way round it still falls, and side by side it still levels out
    @Test
    void waterStillFallsAndLevelsSideways() {
        KoperPipes<String> p = new KoperPipes<String>().headPerBlock(0.05);
        p.tank("top", 2, 16000);
        p.pipe("pipe", 1, 100, KoperPipes.DEFAULT_BURST);
        p.tank("bottom", 0, 16000);
        p.connect("top", "pipe");
        p.connect("pipe", "bottom");
        p.setAmount("top", 8000);
        for (int t = 0; t < 20000; t++) p.tick();
        assertTrue(p.amount("bottom") > p.amount("top"), "bottom " + p.amount("bottom") + ", top " + p.amount("top"));

        KoperPipes<String> side = new KoperPipes<String>().headPerBlock(0.05);
        side.tank("a", 0, 4000);
        side.tank("b", 0, 4000);
        side.connect("a", "b");
        side.setAmount("a", 4000);
        for (int t = 0; t < 20000; t++) side.tick();
        assertEquals(side.amount("a"), side.amount("b"), 20);
    }

    @Test
    void pumpLiftsAndStops() {
        KoperPipes<String> p = new KoperPipes<String>().headPerBlock(0);
        p.tank("well", 0, 4000);
        p.tank("roof", 0, 4000);
        p.pump("well", "roof", 100, 0.5);
        p.setAmount("well", 4000);
        for (int t = 0; t < 1000; t++) p.tick();
        assertEquals(0.5, p.fill("roof") - p.fill("well"), 1e-3);
        p.stopPump("well", "roof");
        for (int t = 0; t < 2000; t++) p.tick();
        assertEquals(p.fill("roof"), p.fill("well"), 1e-3);
    }

    @Test
    void pumpDirectionIndependentOfStorageOrder() {
        KoperPipes<String> p = new KoperPipes<String>().headPerBlock(0);
        p.tank("a", 0, 1000);
        p.tank("b", 0, 1000);
        p.connect("b", "a"); // edge stored b->a
        p.pump("a", "b", 100, 0.3);
        p.setAmount("a", 1000);
        for (int t = 0; t < 500; t++) p.tick();
        assertEquals(0.3, p.fill("b") - p.fill("a"), 1e-3);
        assertTrue(p.flow("a", "b") >= -1e-9);
    }

    @Test
    void overpressureBurstsThePipeOnce() {
        List<String> burst = new ArrayList<>();
        KoperPipes<String> p = new KoperPipes<String>().headPerBlock(0);
        p.onBurst((key, fill) -> { burst.add(key); p.remove(key); });
        p.tank("source", 0, 100_000);
        p.pipe("weak", 0, 1000, 1.2);
        p.tank("dead_end", 0, 10);
        p.pump("source", "weak", 400, 2.0);
        p.connect("weak", "dead_end");
        p.setAmount("source", 100_000);
        for (int t = 0; t < 400; t++) p.tick();
        assertEquals(List.of("weak"), burst);
        assertFalse(p.keyed().contains("weak"));
    }

    @Test
    void valveSplitsFlow() {
        KoperPipes<String> p = new KoperPipes<String>().headPerBlock(0);
        p.tank("a", 0, 1000);
        p.tank("b", 0, 1000);
        p.connect("a", "b");
        p.valve("a", "b", false);
        p.setAmount("a", 1000);
        for (int t = 0; t < 100; t++) p.tick();
        assertEquals(0, p.amount("b"), 1e-9);
        p.valve("a", "b", true);
        for (int t = 0; t < 100; t++) p.tick();
        assertEquals(500, p.amount("b"), 1e-3);
    }

    @Test
    void removingAMiddlePipeKeepsKeysStraight() {
        KoperPipes<String> p = new KoperPipes<String>().headPerBlock(0);
        p.pipe("a", 0);
        p.pipe("b", 0);
        p.pipe("c", 0);
        p.connect("a", "b");
        p.connect("b", "c");
        p.setAmount("c", 300);
        assertEquals(0, p.remove("a"), 1e-9);
        assertEquals(300, p.amount("c"), 1e-9);
        assertEquals(2, p.keyed().size());
        assertEquals("c", p.keyed().key(p.keyed().id("c")));
        for (int t = 0; t < 200; t++) p.tick();
        assertEquals(150, p.amount("b"), 1e-3);
    }

    @Test
    void unloadKeepsContentsUntilThePipeReturns() {
        KoperPipes<String> p = new KoperPipes<String>().headPerBlock(0);
        p.pipe("a", 0);
        p.pipe("b", 0);
        p.connect("a", "b");
        p.setAmount("b", 400);
        p.unload("b");
        assertEquals(400, p.amounts().get("b"), 1e-9);
        p.pipe("b", 0);
        assertEquals(400, p.amount("b"), 1e-9);
    }

    @Test
    void restoreWaitsForNodesThatAreNotThereYet() {
        KoperPipes<String> p = new KoperPipes<String>().headPerBlock(0);
        p.pipe("here", 0);
        p.restore(java.util.Map.of("here", 100.0, "later", 250.0));
        assertEquals(100, p.amount("here"), 1e-9);
        assertEquals(2, p.amounts().size());
        p.pipe("later", 0);
        assertEquals(250, p.amount("later"), 1e-9);
        assertEquals(0, p.keyed().pendingCount());
    }

    @Test
    void aValveGivesBackTheConductanceItClosedOn() {
        KoperPipes<String> p = new KoperPipes<String>().headPerBlock(0);
        p.tank("t", 0, 16_000);
        p.pipe("x", 0);
        p.connect("t", "x", KoperPipes.TANK_CONDUCTANCE);
        int e = p.keyed().edge("t", "x");
        p.valve("x", "t", false);                 // either order names the same valve
        assertEquals(0, p.keyed().graph().conductance(e));
        p.valve("t", "x", true);
        assertEquals(KoperPipes.TANK_CONDUCTANCE, p.keyed().graph().conductance(e));
        p.valve("t", "x", true);                  // opening an open valve leaves it alone
        assertEquals(KoperPipes.TANK_CONDUCTANCE, p.keyed().graph().conductance(e));
        p.valve("t", "x", false);
        p.remove("x");                            // a broken end forgets its valve
        p.pipe("x", 0);
        p.connect("t", "x", 10);
        p.valve("t", "x", false);
        p.valve("t", "x", true);
        assertEquals(10, p.keyed().graph().conductance(p.keyed().edge("t", "x")));
    }
}
