package com.koper.koper_lib.api.simu.route;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KoperRoutesTest {
    private record Got(String at, String what, long tick) {}

    private static long run(KoperRoutes<String, String> r, int ticks) {
        for (int i = 0; i < ticks; i++) r.tick();
        return ticks;
    }

    @Test
    void packetTakesTheFastestWayToASinkThatWantsIt() {
        KoperRoutes<String, String> r = new KoperRoutes<>();
        List<Got> got = new ArrayList<>();
        long[] t = {0};
        r.onDeliver((at, what) -> got.add(new Got(at, what, t[0])));
        // a -> b -> sink is 2+2, a -> slow -> sink is 10, a -> picky refuses ore
        r.link("a", "b", 2, 8);  r.link("b", "sink", 2, 8);
        r.link("a", "slow", 5, 8);  r.link("slow", "sink", 5, 8);
        r.link("a", "picky", 1, 8);
        r.sink("sink", s -> true);
        r.sink("picky", s -> s.equals("gold"));
        assertTrue(r.send("a", "ore"));
        assertTrue(r.send("a", "gold"));
        for (int i = 0; i < 6; i++) { t[0]++; r.tick(); }
        assertEquals(List.of(new Got("picky", "gold", 1), new Got("sink", "ore", 4)), got);
        assertEquals(0, r.inTransit());
        assertEquals(-1, r.nextArrivalIn(), "quiet once everything landed");
    }

    @Test
    void aFullBeltMakesPacketsQueueInOrder() {
        KoperRoutes<String, String> r = new KoperRoutes<>();
        List<String> got = new ArrayList<>();
        r.onDeliver((at, what) -> got.add(what));
        r.link("a", "sink", 3, 1);
        r.sink("sink", s -> true);
        for (String s : new String[]{"1", "2", "3"}) assertTrue(r.send("a", s));
        assertEquals(1, r.inTransit());
        assertEquals(2, r.waiting());
        run(r, 9);
        assertEquals(List.of("1", "2", "3"), got);
        assertEquals(0, r.waiting());
    }

    @Test
    void packetsRerouteWhenALinkAheadGoesAway() {
        KoperRoutes<String, String> r = new KoperRoutes<>();
        List<String> got = new ArrayList<>();
        r.onDeliver((at, what) -> got.add(at));
        r.link("a", "b", 1, 8);  r.link("b", "sink", 1, 8);
        r.link("b", "c", 3, 8);  r.link("c", "sink2", 3, 8);
        r.sink("sink", s -> true);  r.sink("sink2", s -> true);
        r.send("a", "x");
        r.unlink("b", "sink");     // while it is still on a -> b
        run(r, 10);
        assertEquals(List.of("sink2"), got);
    }

    @Test
    void stuckPacketsWaitAndLeaveWhenARouteAppears() {
        KoperRoutes<String, String> r = new KoperRoutes<>();
        List<String> stuck = new ArrayList<>(), got = new ArrayList<>();
        r.onStuck((at, what) -> stuck.add(at));
        r.onDeliver((at, what) -> got.add(at));
        r.link("a", "b", 1, 8);  r.link("b", "sink", 1, 8);
        r.sink("sink", s -> true);
        assertFalse(r.send("lonely", "x"), "unknown node");
        r.send("a", "x");
        r.unlink("b", "sink");
        run(r, 5);
        assertEquals(List.of("b"), stuck, "onStuck fires once, not every tick");
        assertEquals(1, r.waiting());
        r.link("b", "sink", 1, 8);
        run(r, 3);
        assertEquals(List.of("sink"), got);
        assertEquals(0, r.waiting());
    }

    @Test
    void aPacketWaitingForRoomOnALinkThatIsRemovedFindsAnotherWay() {
        KoperRoutes<String, String> r = new KoperRoutes<>();
        List<String> got = new ArrayList<>();
        r.onDeliver((at, what) -> got.add(what + "@" + at));
        r.link("a", "sink", 5, 1);
        r.link("a", "detour", 4, 8);  r.link("detour", "sink", 4, 8);
        r.sink("sink", s -> true);
        r.send("a", "1");
        r.send("a", "2");          // the belt is full: waits at a for it
        r.unlink("a", "sink");
        run(r, 12);
        assertEquals(List.of("1@sink", "2@sink"), got, "1 was already on the belt, 2 took the detour");
    }

    @Test
    void removingANodeHandsBackWhatWasInsideOrHeadingIn() {
        KoperRoutes<String, String> r = new KoperRoutes<>();
        List<String> stuck = new ArrayList<>();
        r.onStuck((at, what) -> stuck.add(what));
        r.link("a", "b", 5, 1);  r.link("b", "sink", 1, 8);
        r.sink("sink", s -> true);
        r.send("a", "on belt");
        r.send("a", "waiting");
        List<String> lost = r.remove("b");
        assertEquals(List.of("on belt"), lost);
        assertEquals(0, r.inTransit());
        run(r, 3);
        assertEquals(1, r.waiting(), "the waiting one is stuck at a now, still the caller's to keep");
        assertEquals(List.of("waiting"), stuck, "it lost its route, so it says so once");
        assertEquals(List.of("waiting"), r.remove("a"));
    }

    @Test
    void sendRefusesWhatNoSinkWouldTake() {
        KoperRoutes<String, String> r = new KoperRoutes<>();
        r.link("a", "sink", 1, 8);
        r.sink("sink", s -> s.startsWith("iron"));
        assertFalse(r.send("a", "dirt"));
        assertEquals(0, r.inTransit());
        assertTrue(r.send("a", "iron ingot"));
    }
}
