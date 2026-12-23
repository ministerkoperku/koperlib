package com.koper.koper_lib.physics;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class KontraMiningPaceTest {
    @Test
    void finishesArePacedByTheBlocksDigTime() {
        Map<UUID, Long> last = new HashMap<>();
        UUID p = UUID.randomUUID();
        float obsidianWithDiamond = 1f / 188f;            // ~9.4 s of digging
        assertTrue(KhysicsNetworking.paceAllows(last, p, obsidianWithDiamond, 1000));
        assertFalse(KhysicsNetworking.paceAllows(last, p, obsidianWithDiamond, 1001), "spam after a finish");
        assertFalse(KhysicsNetworking.paceAllows(last, p, obsidianWithDiamond, 1000 + 131));
        assertTrue(KhysicsNetworking.paceAllows(last, p, obsidianWithDiamond, 1000 + 132), "70 % of 188 ticks");
    }

    @Test
    void instantBlocksAreNotPacedAndUnbreakableOnesNeverPass() {
        Map<UUID, Long> last = new HashMap<>();
        UUID p = UUID.randomUUID();
        assertTrue(KhysicsNetworking.paceAllows(last, p, 1.5f, 5));
        assertTrue(KhysicsNetworking.paceAllows(last, p, 1.5f, 5));
        assertFalse(KhysicsNetworking.paceAllows(last, UUID.randomUUID(), 0f, 5), "hardness -1 digs at 0");
        assertFalse(KhysicsNetworking.paceAllows(last, UUID.randomUUID(), Float.NaN, 5));
    }
}
