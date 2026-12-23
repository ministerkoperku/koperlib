package com.koper.koper_lib.api.simu.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SimuNetworkTest {
    private static final double EPS = 1e-9;

    @Test
    void twoNodesLevelOutAndConserve() {
        SimuNetwork net = new SimuNetwork();
        SimuGraph g = net.graph();
        int a = g.addNode(1000, 0), b = g.addNode(1000, 0);
        g.addEdge(a, b, 100);
        net.setAmount(a, 1000);
        for (int t = 0; t < 200; t++) net.tick();
        assertEquals(1000, g.total(), EPS);
        assertEquals(500, g.amount(a), 1e-3);
        assertEquals(500, g.amount(b), 1e-3);
    }

    @Test
    void stiffEdgeNeverGoesNegativeOrOscillatesOut() {
        // conductance far above capacity: needs substeps and the outflow clamp
        SimuNetwork net = new SimuNetwork().maxSubsteps(2);
        SimuGraph g = net.graph();
        int hub = g.addNode(10, 0);
        int[] leaves = new int[6];
        for (int i = 0; i < leaves.length; i++) {
            leaves[i] = g.addNode(10, 0);
            g.addEdge(hub, leaves[i], 10_000);
        }
        net.setAmount(hub, 10);
        for (int t = 0; t < 500; t++) {
            net.tick();
            for (int i = 0; i < g.nodeCount(); i++) assertTrue(g.amount(i) >= 0, "negative at " + i);
            assertEquals(10, g.total(), EPS);
        }
    }

    @Test
    void heightMakesItFlowDownhill() {
        SimuNetwork net = new SimuNetwork();
        SimuGraph g = net.graph();
        int top = g.addNode(1000, 0.5), bottom = g.addNode(1000, 0);
        g.addEdge(top, bottom, 200);
        net.setAmount(top, 600);
        for (int t = 0; t < 500; t++) net.tick();
        // equal pressure: fillTop + 0.5 == fillBottom, total 0.6
        assertEquals(0.05, g.fill(top), 1e-3);
        assertEquals(0.55, g.fill(bottom), 1e-3);
    }

    @Test
    void liftPumpsUphillAgainstPressure() {
        SimuNetwork net = new SimuNetwork();
        SimuGraph g = net.graph();
        int low = g.addNode(1000, 0), high = g.addNode(1000, 0);
        int e = g.addEdge(low, high, 200);
        net.setAmount(low, 1000);
        net.setLift(e, 0.4);
        for (int t = 0; t < 500; t++) net.tick();
        assertEquals(0.4, g.fill(high) - g.fill(low), 1e-3);
        assertTrue(net.flow(e) >= -EPS);
    }

    @Test
    void closedValveHoldsAndOpenFlows() {
        SimuNetwork net = new SimuNetwork();
        SimuGraph g = net.graph();
        int a = g.addNode(1000, 0), b = g.addNode(1000, 0);
        int e = g.addEdge(a, b, 0);
        net.setAmount(a, 800);
        for (int t = 0; t < 100; t++) net.tick();
        assertEquals(800, g.amount(a), EPS);
        net.setConductance(e, 100);
        for (int t = 0; t < 200; t++) net.tick();
        assertEquals(400, g.amount(b), 1e-3);
    }

    @Test
    void separateIslandsAndSleep() {
        SimuNetwork net = new SimuNetwork().sleepTicks(5);
        SimuGraph g = net.graph();
        int a = g.addNode(1, 0), b = g.addNode(1, 0);
        int c = g.addNode(1, 0), d = g.addNode(1, 0);
        g.addEdge(a, b, 0.1);
        g.addEdge(c, d, 0.1);
        assertEquals(2, net.islandCount());
        assertNotEquals(net.island(a), net.island(c));
        // nothing to move: both islands fall asleep
        for (int t = 0; t < 6; t++) net.tick();
        assertEquals(0, net.awakeIslands());
        assertEquals(0, net.tick());
        // poking one wakes only that one
        net.setAmount(a, 1);
        assertFalse(net.asleep(a));
        assertTrue(net.asleep(c));
        assertEquals(1, net.tick());
    }

    @Test
    void inflowWakesAndDrainStopsAtEmpty() {
        SimuNetwork net = new SimuNetwork().sleepTicks(3);
        SimuGraph g = net.graph();
        int a = g.addNode(100, 0);
        net.setInflow(a, 5);
        for (int t = 0; t < 10; t++) net.tick();
        assertEquals(50, g.amount(a), EPS);
        net.setInflow(a, -20);
        for (int t = 0; t < 10; t++) net.tick();
        assertEquals(0, g.amount(a), EPS);
    }

    @Test
    void burstFiresAfterStreakAndListenerMayRemove() {
        int[] bursts = {0};
        SimuNetwork net = new SimuNetwork().burstTicks(3);
        SimuGraph g = net.graph();
        int a = g.addNode(100, 0);
        int b = g.addNode(100, 0);
        g.addEdge(a, b, 10);
        g.setBurst(b, 1.2);
        net.onBurst((node, fill) -> {
            bursts[0]++;
            assertTrue(fill > 1.2);
            g.removeNode(node, null);
        });
        net.setInflow(a, 200); // keeps both far over 120 %
        for (int t = 0; t < 10; t++) net.tick();
        assertEquals(1, bursts[0]);
        assertEquals(1, g.nodeCount());
        assertEquals(0, g.edgeCount());
    }

    @Test
    void removeNodeMovesLastAndKeepsEdges() {
        SimuGraph g = new SimuGraph();
        int a = g.addNode(1, 0), b = g.addNode(2, 0), c = g.addNode(3, 0);
        g.addEdge(b, c, 1);
        int[] moved = {-1, -1};
        g.setAmount(a, 0.5);
        assertEquals(0.5, g.removeNode(a, (from, to) -> { moved[0] = from; moved[1] = to; }));
        assertArrayEquals(new int[]{2, 0}, moved);
        assertEquals(3, g.capacity(0));
        assertEquals(1, g.edgeCount());
        assertEquals(1, g.edgeA(0));
        assertEquals(0, g.edgeB(0));
    }

    @Test
    void budgetCarriesOverRoundRobin() {
        SimuNetwork net = new SimuNetwork();
        SimuGraph g = net.graph();
        for (int i = 0; i < 4; i++) {
            int a = g.addNode(1, 0), b = g.addNode(1, 0);
            g.addEdge(a, b, 0.1);
            net.setAmount(a, 1);
        }
        // a zero budget still steps one island per tick, never zero, so nothing starves
        assertEquals(1, net.tick(0));
        assertEquals(1, net.tick(0));
        assertEquals(4, net.tick());
    }

    @Test
    void growsPastInitialArrays() {
        SimuNetwork net = new SimuNetwork();
        SimuGraph g = net.graph();
        int prev = g.addNode(10, 0);
        net.setAmount(prev, 10 * 100);
        for (int i = 1; i < 100; i++) {
            int n = g.addNode(10, 0);
            g.addEdge(prev, n, 5);
            prev = n;
        }
        for (int t = 0; t < 50; t++) net.tick();
        assertEquals(1000, g.total(), 1e-6);
        assertEquals(1, net.islandCount());
    }
    @Test
    void tinySourceKeepsItsIslandAwake() {
        // the drip changes fill by 1e-7 a tick, under epsilon. it used to put the island to sleep
        // after 40 ticks and the drip stopped adding anything
        SimuNetwork net = new SimuNetwork();
        SimuGraph g = net.graph();
        int tank = g.addNode(1000, 0), pipe = g.addNode(1000, 0);
        g.addEdge(tank, pipe, 100);
        net.setInflow(tank, 1e-4);
        for (int t = 0; t < 1000; t++) net.tick();
        assertEquals(0.1, g.total(), 1e-9);
        assertFalse(net.asleep(tank));
    }

    @Test
    void drainOnEmptyNodeReportsUnmetAndMaySleep() {
        SimuNetwork net = new SimuNetwork();
        SimuGraph g = net.graph();
        int a = g.addNode(100, 0);
        net.setAmount(a, 5);
        net.setInflow(a, -2);
        net.tick();
        assertEquals(0, net.unmet(a), EPS);
        net.tick();
        net.tick();                         // 5 - 2 - 2 - only 1 left of 2
        assertEquals(1, net.unmet(a), EPS);
        for (int t = 0; t < 100; t++) net.tick();
        assertEquals(2, net.unmet(a), EPS);
        assertTrue(net.asleep(a), "an empty drain does nothing, so it can sleep");
    }

    @Test
    void inflowCanStopAtCapacity() {
        SimuNetwork net = new SimuNetwork().inflowStopsAtCapacity(true);
        SimuGraph g = net.graph();
        int a = g.addNode(10, 0);
        net.setInflow(a, 4);
        for (int t = 0; t < 3; t++) net.tick();
        assertEquals(10, g.amount(a), EPS);
        assertEquals(2, net.unmet(a), EPS);
        for (int t = 0; t < 100; t++) net.tick();
        assertTrue(net.asleep(a));
    }
    @Test
    void adjacencySurvivesRandomEditsAndMatchesABruteForceScan() {
        java.util.Random r = new java.util.Random(42);
        SimuGraph g = new SimuGraph();
        for (int round = 0; round < 3000; round++) {
            int op = r.nextInt(10);
            if (op < 3 || g.nodeCount() < 2) g.addNode(1 + r.nextInt(10), 0);
            else if (op < 7) {
                int a = r.nextInt(g.nodeCount()), b = r.nextInt(g.nodeCount());
                if (a != b && g.findEdge(a, b) < 0) g.addEdge(a, b, 1);
            } else if (op < 9 && g.edgeCount() > 0) g.removeEdge(r.nextInt(g.edgeCount()));
            else g.removeNode(r.nextInt(g.nodeCount()), null);

            if (round % 50 != 0) continue;
            int degreeSum = 0;
            for (int n = 0; n < g.nodeCount(); n++) degreeSum += g.degree(n);
            assertEquals(2 * g.edgeCount(), degreeSum);
            for (int k = 0; k < 40 && g.nodeCount() >= 2; k++) {
                int a = r.nextInt(g.nodeCount()), b = r.nextInt(g.nodeCount());
                int brute = -1;
                for (int e = 0; e < g.edgeCount(); e++)
                    if ((g.edgeA(e) == a && g.edgeB(e) == b) || (g.edgeA(e) == b && g.edgeB(e) == a)) brute = e;
                int found = g.findEdge(a, b);
                assertEquals(brute >= 0, found >= 0, "edge " + a + "-" + b);
                if (found >= 0) assertTrue((g.edgeA(found) == a && g.edgeB(found) == b) || (g.edgeA(found) == b && g.edgeB(found) == a));
            }
        }
    }

    @Test
    void connectingManyNodesIsNotQuadratic() {
        // a 20k-node chain: the old linear find + remove made this take seconds
        SimuGraph g = new SimuGraph();
        int n = 20_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            g.addNode(1, 0);
            if (i > 0 && g.findEdge(i - 1, i) < 0) g.addEdge(i - 1, i, 1);
        }
        for (int i = 0; i < n / 2; i++) g.removeNode(r(i, g.nodeCount()), null);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms < 2000, "took " + ms + " ms");
    }

    private static int r(int i, int count) { return (int) ((i * 2654435761L) % count); }

    @Test
    void unloadKeepsTheNodesSetupNotJustItsAmount() {
        SimuKeyedNetwork<String> net = new SimuKeyedNetwork<>();
        net.put("burner", 100, 0);
        net.setAmount("burner", 40);
        net.setInflow("burner", 3);
        net.setRelax("burner", 0.1, 0.25);
        net.setBurst("burner", 1.5);
        net.unload("burner");
        assertFalse(net.contains("burner"));
        assertEquals(40, net.amounts().get("burner"), 1e-12);
        net.put("burner", 100, 0);
        int id = net.id("burner");
        assertEquals(40, net.amount("burner"), 1e-12);
        assertEquals(3, net.graph().inflow(id), 1e-12);
        assertEquals(0.1, net.graph().relaxRate(id), 1e-12);
        assertEquals(0.25, net.graph().relaxTarget(id), 1e-12);
        assertEquals(1.5, net.graph().burst(id), 1e-12);
        assertEquals(0, net.pendingCount());

        // an empty node with a setup still comes back with it, a plain empty one leaves nothing behind
        net.put("cold", 10, 0);
        net.setInflow("cold", 1);
        net.put("plain", 10, 0);
        net.unload("cold");
        net.unload("plain");
        assertEquals(1, net.pendingCount());
        assertFalse(net.amounts().containsKey("cold"));
        // a save restored while it is away keeps the setup and takes the amount
        net.restore(java.util.Map.of("cold", 4.0));
        net.put("cold", 10, 0);
        assertEquals(4, net.amount("cold"), 1e-12);
        assertEquals(1, net.graph().inflow(net.id("cold")), 1e-12);
    }

    @Test
    void aNaNFromTheModCannotPoisonAnIsland() {
        SimuKeyedNetwork<String> net = new SimuKeyedNetwork<>();
        net.put("a", 100, Double.NaN);
        net.put("b", 100, 0);
        net.put("c", 100, 0);
        net.setAmount("a", 50);
        int ab = net.connect("a", "b", Double.NaN);
        net.connect("b", "c", 10);
        net.setInflow("c", Double.POSITIVE_INFINITY);
        net.setAmount("b", Double.NaN);
        net.network().setLift(ab, Double.NaN);
        net.put("a", 100, Double.NEGATIVE_INFINITY);
        for (int t = 0; t < 50; t++) net.tick();
        double total = net.network().graph().total();
        assertTrue(Double.isFinite(total), "total went " + total);
        assertEquals(50, net.amount("a"), 1e-9, "a NaN edge counts as closed");
        net.network().setConductance(ab, 10);
        for (int t = 0; t < 400; t++) net.tick();
        assertEquals(50, net.network().graph().total(), 1e-9);
    }
}
