package com.koper.koper_lib.api.simu.heat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KoperHeatTest {
    @Test
    void heatFlowsHotToColdAndConserves() {
        KoperHeat<String> h = new KoperHeat<>();
        h.body("a", 100, 0);
        h.body("b", 100, 0);
        h.setTemperature("a", 220);
        h.connect("a", "b", 10);
        for (int t = 0; t < 500; t++) h.tick();
        assertEquals(120, h.temperature("a"), 0.01);
        assertEquals(120, h.temperature("b"), 0.01);
    }

    @Test
    void burnerSettlesWhereLossMatchesInput() {
        KoperHeat<String> h = new KoperHeat<String>().ambient(20);
        h.body("furnace", 50, 0);
        h.exposeToAmbient("furnace", 0.05);
        h.heat("furnace", 100);
        for (int t = 0; t < 2000; t++) h.tick();
        // steady: 0.05 * 50 * (T - 20) = 100  ->  T = 60
        assertEquals(60, h.temperature("furnace"), 0.05);
    }

    @Test
    void exposedBodyCoolsToAmbientAndSleeps() {
        KoperHeat<String> h = new KoperHeat<String>().ambient(20);
        h.body("ingot", 10, 0);
        h.setTemperature("ingot", 900);
        h.exposeToAmbient("ingot", 0.1);
        for (int t = 0; t < 2000; t++) h.tick();
        assertEquals(20, h.temperature("ingot"), 0.01);
        assertTrue(h.keyed().network().asleep(h.keyed().id("ingot")));
        h.ambient(40);                      // a hotter day wakes it and it follows
        for (int t = 0; t < 2000; t++) h.tick();
        assertEquals(40, h.temperature("ingot"), 0.01);
    }

    @Test
    void separateMachinesStaySeparateIslands() {
        KoperHeat<String> h = new KoperHeat<>();
        h.body("x", 10, 0);
        h.body("y", 10, 0);
        h.exposeToAmbient("x", 0.1);
        h.exposeToAmbient("y", 0.1);
        h.tick();
        assertNotEquals(h.keyed().network().island(h.keyed().id("x")), h.keyed().network().island(h.keyed().id("y")));
    }

    @Test
    void overheatFiresAfterTheStreak() {
        KoperHeat<String> h = new KoperHeat<String>().overheatTicks(10);
        List<String> hot = new ArrayList<>();
        h.onOverheat((key, temp) -> hot.add(key));
        h.body("boiler", 10, 100);
        h.heat("boiler", 200);
        for (int t = 0; t < 30 && hot.isEmpty(); t++) h.tick();
        assertEquals(List.of("boiler"), hot);
    }

    @Test
    void aHotBodyComesBackHotAfterAnUnloadOrARestore() {
        KoperHeat<String> h = new KoperHeat<>();
        h.body("boiler", 50, 800);
        h.setTemperature("boiler", 400);
        h.unload("boiler");
        h.body("boiler", 50, 800);
        assertEquals(400, h.temperature("boiler"), 1e-9);

        var saved = h.keyed().amounts();
        KoperHeat<String> after = new KoperHeat<>();
        after.keyed().restore(saved);           // the save loads before the block does
        after.body("boiler", 50, 800);
        assertEquals(400, after.temperature("boiler"), 1e-9);
        after.body("new", 50, 0);
        assertEquals(after.ambient(), after.temperature("new"), 1e-9);
        after.ambient(Double.NaN);
        assertEquals(20, after.ambient(), 1e-9);
    }
}
