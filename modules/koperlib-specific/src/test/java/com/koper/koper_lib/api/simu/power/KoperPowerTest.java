package com.koper.koper_lib.api.simu.power;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KoperPowerTest {
    @Test
    void generatorChargesBatteryThroughWiresAndStopsWhenFull() {
        KoperPower<String> p = new KoperPower<>();
        p.node("gen", 100);
        p.wire("w");
        p.battery("bat", 10_000);
        p.connect("gen", "w");
        p.connect("w", "bat");
        p.generate("gen", 50);
        for (int t = 0; t < 2000; t++) p.tick();
        double total = p.charge("gen") + p.charge("w") + p.charge("bat");
        assertEquals(10_200, total, 1e-3);  // everything full, nothing past capacity
        assertTrue(p.wasted("gen") > 0);
        assertEquals(1, p.voltage("bat"), 1e-6);
    }

    @Test
    void consumerIsSatisfiedWhileSupplyKeepsUp() {
        KoperPower<String> p = new KoperPower<>();
        p.node("gen", 100);
        p.node("lamp", 50);
        p.connect("gen", "lamp");
        p.generate("gen", 20);
        p.consume("lamp", 10);
        for (int t = 0; t < 400; t++) p.tick();
        assertEquals(1, p.satisfaction("lamp"), 1e-9);
        assertEquals(10, p.current("gen", "lamp"), 1e-3);
    }

    @Test
    void brownoutWhenDemandExceedsGeneration() {
        KoperPower<String> p = new KoperPower<>();
        p.node("gen", 100);
        p.node("press", 50);
        p.connect("gen", "press");
        p.generate("gen", 10);
        p.consume("press", 40);
        for (int t = 0; t < 400; t++) p.tick();
        assertEquals(0.25, p.satisfaction("press"), 0.02);
        assertEquals(1, p.satisfaction("gen"));
    }

    @Test
    void batteryCarriesTheLoadAfterTheGeneratorStops() {
        KoperPower<String> p = new KoperPower<>();
        p.battery("bat", 1000);
        p.node("lamp", 10);
        p.connect("bat", "lamp");
        p.setCharge("bat", 1000);
        p.consume("lamp", 5);
        for (int t = 0; t < 100; t++) p.tick();
        assertEquals(1, p.satisfaction("lamp"), 1e-9);
        for (int t = 0; t < 300; t++) p.tick();
        assertTrue(p.satisfaction("lamp") < 0.5, "a drained battery browns out the lamp");
    }

    @Test
    void openSwitchStopsTheCurrent() {
        KoperPower<String> p = new KoperPower<>();
        p.node("gen", 100);
        p.node("lamp", 50);
        p.connect("gen", "lamp");
        p.generate("gen", 20);
        p.consume("lamp", 10);
        p.setSwitch("gen", "lamp", false);
        for (int t = 0; t < 200; t++) p.tick();
        assertEquals(0, p.satisfaction("lamp"), 1e-9);
        assertEquals(0, p.current("gen", "lamp"));
    }

    @Test
    void aSwitchClosesBackToTheWiresOwnConductance() {
        KoperPower<String> p = new KoperPower<>();
        p.node("a", 100);
        p.node("b", 100);
        p.connect("a", "b", 25);
        int e = p.keyed().edge("a", "b");
        p.setSwitch("a", "b", false);
        assertEquals(0, p.keyed().graph().conductance(e));
        p.setSwitch("b", "a", true);
        assertEquals(25, p.keyed().graph().conductance(e));
    }
}
