package com.koper.koper_lib.api.simu.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SimuFieldTest {
    private static long p(int x, int y, int z) { return SimuField.pack(x, y, z); }

    @Test
    void packingRoundTripsNegativeCoordinates() {
        for (int[] c : new int[][]{{0, 0, 0}, {-1, -64, -1}, {29_999_999, 319, -29_999_999}, {-20_000_000, 2047, 123}}) {
            long q = p(c[0], c[1], c[2]);
            assertEquals(c[0], SimuField.x(q));
            assertEquals(c[1], SimuField.y(q));
            assertEquals(c[2], SimuField.z(q));
        }
    }

    @Test
    void spreadsAndConservesInAClosedRoom() {
        // 5x3x5 room, walls everywhere else
        SimuField f = new SimuField(q -> {
            int x = SimuField.x(q), y = SimuField.y(q), z = SimuField.z(q);
            return x >= 0 && x < 5 && y >= 0 && y < 3 && z >= 0 && z < 5;
        }).epsilon(0);
        f.add(p(2, 1, 2), 75);
        for (int t = 0; t < 600; t++) f.tick();
        assertEquals(75, f.total(), 1e-9);
        assertEquals(75, f.cellCount());
        assertEquals(1.0, f.get(p(0, 0, 0)), 1e-3);
        assertEquals(1.0, f.get(p(4, 2, 4)), 1e-3);
        assertEquals(0, f.get(p(5, 1, 2)));
    }

    @Test
    void neverNegativeAndDecayIsAccounted() {
        SimuField f = new SimuField(q -> true).decay(0.01).epsilon(1e-6);
        f.add(p(0, 64, 0), 100);
        for (int t = 0; t < 200; t++) {
            f.tick();
            for (int dx = -3; dx <= 3; dx++) assertTrue(f.get(p(dx, 64, 0)) >= 0);
        }
        assertEquals(100, f.total() + f.vanished(), 1e-6);
        assertTrue(f.vanished() > 80);
    }

    @Test
    void sinkDrainsAtTheVent() {
        long vent = p(3, 0, 0);
        SimuField f = new SimuField(q -> SimuField.y(q) == 0 && SimuField.z(q) == 0 && SimuField.x(q) >= 0 && SimuField.x(q) <= 3)
            .sink(q -> q == vent ? 0.5 : 0);
        f.add(p(0, 0, 0), 10);
        for (int t = 0; t < 2000; t++) f.tick();
        assertEquals(0, f.cellCount());
        assertEquals(10, f.vanished(), 1e-9);
    }

    @Test
    void capStopsSpreadingAndClosingACellReturnsItsContents() {
        boolean[] door = {true};
        long doorway = p(1, 0, 0);
        SimuField f = new SimuField(q -> q != doorway || door[0]).maxCells(3).epsilon(0);
        f.add(p(0, 0, 0), 9);
        for (int t = 0; t < 50; t++) f.tick();
        assertEquals(3, f.cellCount());
        assertEquals(9, f.total(), 1e-9);
        door[0] = false;
        double held = f.invalidate(doorway);
        assertTrue(held > 0);
        assertEquals(9 - held, f.total(), 1e-9);
        assertFalse(f.add(doorway, 1));
    }

    @Test
    void dropChunkForgetsOnlyThatColumn() {
        SimuField f = new SimuField(q -> true).epsilon(0);
        f.add(p(1, 0, 1), 1);
        f.add(p(17, 0, 1), 2);
        assertEquals(1, f.dropChunk(0, 0), 1e-9);
        assertEquals(0, f.get(p(1, 0, 1)));
        assertEquals(2, f.get(p(17, 0, 1)));
    }

    @Test
    void anOpenAirPuffFadesCompletelyWithEverythingAccounted() {
        SimuField f = new SimuField(q -> true).epsilon(1e-3);
        f.add(p(0, 100, 0), 1.0);
        int t = 0;
        while (f.cellCount() > 0 && t < 5000) { f.tick(); t++; }
        assertEquals(0, f.cellCount(), "a thin cloud must not leave residue forever");
        assertEquals(1.0, f.vanished(), 1e-9);
    }

    @Test
    void nanFromTheModStaysOut() {
        SimuField f = new SimuField(q -> true).decay(Double.NaN).sink(q -> Double.NaN);
        assertFalse(f.add(p(0, 0, 0), Double.NaN));
        assertFalse(f.add(p(0, 0, 0), Double.POSITIVE_INFINITY));
        f.add(p(0, 0, 0), 10);
        for (int t = 0; t < 20; t++) f.tick();
        assertTrue(Double.isFinite(f.total()), "total " + f.total());
        assertEquals(10, f.total() + f.vanished(), 1e-9);
    }
}
