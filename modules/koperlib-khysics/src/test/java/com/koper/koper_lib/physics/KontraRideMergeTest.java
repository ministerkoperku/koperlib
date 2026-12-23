package com.koper.koper_lib.physics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

class KontraRideMergeTest {
    private static List<AABB> plate(int side, double size) {
        List<AABB> boxes = new ArrayList<>();
        for (int x = 0; x < side; x++) for (int z = 0; z < side; z++)
            boxes.add(new AABB(x * size, 0, z * size, (x + 1) * size, size, (z + 1) * size));
        java.util.Collections.shuffle(boxes, new java.util.Random(7));
        return boxes;
    }

    private static double volume(List<AABB> boxes) {
        double sum = 0;
        for (AABB b : boxes) sum += (b.maxX - b.minX) * (b.maxY - b.minY) * (b.maxZ - b.minZ);
        return sum;
    }

    @Test
    void aMicroFloorBecomesOneBox() {
        List<AABB> merged = KontraRide.mergedBoxes(plate(20, 0.25));
        assertEquals(1, merged.size());
        assertEquals(5.0, merged.getFirst().maxX - merged.getFirst().minX, 1.0e-9);
        assertEquals(5.0, merged.getFirst().maxZ - merged.getFirst().minZ, 1.0e-9);
    }

    @Test
    void aFloorWithAHoleKeepsItsHole() {
        List<AABB> boxes = plate(5, 1.0);
        boxes.removeIf(b -> b.minX == 2 && b.minZ == 2);
        List<AABB> merged = KontraRide.mergedBoxes(boxes);
        assertTrue(merged.size() > 1, "a hole cannot be one box");
        assertEquals(24.0, volume(merged), 1.0e-9);
        for (AABB b : merged)
            assertTrue(b.maxX <= 2 || b.minX >= 3 || b.maxZ <= 2 || b.minZ >= 3, "a box covers the hole: " + b);
    }

    @Test
    void stepsAtDifferentHeightsStaySeparate() {
        List<AABB> merged = KontraRide.mergedBoxes(new ArrayList<>(List.of(
                new AABB(0, 0, 0, 1, 1, 1), new AABB(1, 0, 0, 2, 0.5, 1))));
        assertEquals(2, merged.size());
    }

    // the old one took seconds on this; the player's own move has only a few milliseconds
    @Test
    void thousandsOfBoxesAreFast() {
        List<AABB> boxes = plate(100, 0.25);
        long began = System.nanoTime();
        List<AABB> merged = KontraRide.mergedBoxes(boxes);
        long ms = (System.nanoTime() - began) / 1_000_000;
        assertEquals(1, merged.size());
        assertTrue(ms < 200, "merging 10000 boxes took " + ms + " ms");
    }
}
