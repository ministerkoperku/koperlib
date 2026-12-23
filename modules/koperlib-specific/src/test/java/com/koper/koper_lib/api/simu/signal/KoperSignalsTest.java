package com.koper.koper_lib.api.simu.signal;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KoperSignalsTest {
    @Test
    void wireFadesWithLossAndArrivesAfterTheDelay() {
        KoperSignals<String> s = new KoperSignals<>();
        s.source("lever", 15);
        s.link("lever", "a", 0, 1);
        s.link("a", "b", 2, 1);
        s.settle();
        assertEquals(14, s.level("a"));
        assertEquals(0, s.level("b"));
        s.tick(); s.tick();          // ticks 0 and 1
        assertEquals(0, s.level("b"));
        s.tick();                    // tick 2: delivered
        assertEquals(13, s.level("b"));
    }

    @Test
    void gatesComputeFromTheirInputsInLinkOrder() {
        KoperSignals<String> s = new KoperSignals<>();
        s.source("x", 15);
        s.source("y", 0);
        s.gate("and", KoperSignals.AND);  s.link("x", "and", 0, 0);  s.link("y", "and", 0, 0);
        s.gate("or", KoperSignals.OR);    s.link("x", "or", 0, 0);   s.link("y", "or", 0, 0);
        s.gate("xor", KoperSignals.XOR);  s.link("x", "xor", 0, 0);  s.link("y", "xor", 0, 0);
        s.gate("not", KoperSignals.NOT);  s.link("x", "not", 0, 0);
        s.gate("minus", (in, n) -> in[0] - in[1]);  s.link("x", "minus", 0, 0);  s.link("y", "minus", 0, 0);
        s.settle();
        assertEquals(0, s.level("and"));
        assertEquals(15, s.level("or"));
        assertEquals(15, s.level("xor"));
        assertEquals(0, s.level("not"));
        assertEquals(15, s.level("minus"));
        s.source("y", 15);
        s.settle();
        assertEquals(15, s.level("and"));
        assertEquals(0, s.level("xor"));
        assertEquals(0, s.level("minus"));
    }

    @Test
    void aQuietNetworkDoesNoWork() {
        KoperSignals<Integer> s = new KoperSignals<>();
        s.source(0, 15);
        for (int i = 1; i < 100; i++) s.link(i - 1, i, 1, 0);
        int total = 0;
        for (int t = 0; t < 120; t++) total += s.tick();
        assertEquals(15, s.level(99));
        assertEquals(-1, s.nextChangeIn());
        assertTrue(total < 300, "evaluations: " + total);
        assertEquals(0, s.tick());
    }

    @Test
    void aDelayedSelfLoopIsAClock() {
        KoperSignals<String> s = new KoperSignals<>();
        s.gate("clock", KoperSignals.NOT);
        s.link("clock", "clock", 1, 0);
        List<Integer> seen = new ArrayList<>();
        for (int t = 0; t < 6; t++) { s.tick(); seen.add(s.level("clock")); }
        assertEquals(List.of(15, 0, 15, 0, 15, 0), seen);
    }

    @Test
    void aZeroDelayLoopIsCutAndReported() {
        KoperSignals<String> s = new KoperSignals<>();
        List<String> reported = new ArrayList<>();
        s.onOscillation(reported::add);
        s.gate("bad", KoperSignals.NOT);
        s.link("bad", "bad", 0, 0);
        int work = s.tick();
        assertTrue(work <= KoperSignals.MAX_EVALS_PER_TICK, "work " + work);
        assertEquals(List.of("bad"), reported);
        assertTrue(s.nextChangeIn() >= 0, "it should try again next tick");
    }

    @Test
    void removingAnInputLetsTheWireFall() {
        KoperSignals<String> s = new KoperSignals<>();
        List<String> changes = new ArrayList<>();
        s.onChange((k, a, b) -> changes.add(k + ":" + a + "->" + b));
        s.source("p", 9);
        s.link("p", "w", 0, 0);
        s.settle();
        assertTrue(s.on("w"));
        s.remove("p");
        s.settle();
        assertEquals(0, s.level("w"));
        assertEquals(0, s.level("p"));
        assertEquals(List.of("p:0->9", "w:0->9", "w:9->0"), changes);
        s.unlink("nobody", "w");
        assertThrows(IllegalArgumentException.class, () -> s.link("a", "b", -1, 0));
    }
}
