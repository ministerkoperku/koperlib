package com.koper.koper_lib.physics;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class KhysDryHullTest {

    // 5x5 floor, walls `height` high, a lid if asked
    private static List<BlockPos> tub(int height, boolean lid) {
        List<BlockPos> out = new ArrayList<>();
        for (int x = 0; x < 5; x++)
            for (int z = 0; z < 5; z++) {
                out.add(new BlockPos(x, 0, z));
                if (lid) out.add(new BlockPos(x, height + 1, z));
                for (int y = 1; y <= height; y++)
                    if (x == 0 || x == 4 || z == 0 || z == 4) out.add(new BlockPos(x, y, z));
            }
        return out;
    }

    private static KhysDryHull.Book book(List<BlockPos> blocks, Set<BlockPos> thin) {
        return KhysDryHull.build(1L, "w", KhysHullAir.scan(1L, blocks), blocks, thin::contains, 0f, 0f, 0f);
    }

    @Test
    void aSealedBoxIsOneDryPocketThatNeverFloods() {
        var book = book(tub(2, true), Set.of());
        assertEquals(1, book.pocketCount());
        assertFalse(book.pocketOpen(0));
        book.flood(1f);
        assertTrue(book.dry(BlockPos.asLong(2, 1, 2)));
        assertFalse(book.dry(BlockPos.asLong(0, 1, 2)), "a wall block is not air");
        assertFalse(book.dry(BlockPos.asLong(2, 5, 2)), "outside the hull");
    }

    @Test
    void anOpenTubFloodsFromTheBottomUp() {
        var book = book(tub(2, false), Set.of());
        assertTrue(book.pocketOpen(0));
        assertTrue(book.dry(BlockPos.asLong(2, 1, 2)));
        book.flood(0.5f);
        assertFalse(book.dry(BlockPos.asLong(2, 1, 2)), "half flooded: the lower layer is wet");
        assertTrue(book.dry(BlockPos.asLong(2, 2, 2)), "half flooded: the upper layer is still dry");
        book.flood(1f);
        assertFalse(book.dry(BlockPos.asLong(2, 2, 2)));
    }

    @Test
    void aSeatInsideTheCabinIsPartOfIt() {
        var blocks = tub(2, true);
        blocks.add(new BlockPos(2, 1, 2));
        var book = book(blocks, new HashSet<>(Set.of(new BlockPos(2, 1, 2))));
        assertTrue(book.dry(BlockPos.asLong(2, 1, 2)));
    }

    @Test
    void twoRoomsAreTwoPockets() {
        var blocks = tub(2, true);
        for (int y = 1; y <= 2; y++) for (int z = 1; z < 4; z++) blocks.add(new BlockPos(2, y, z));
        assertEquals(2, book(blocks, Set.of()).pocketCount());
    }

    @Test
    void aWorldPointFindsItsCellUnderAPose() {
        var blocks = tub(2, true);
        var book = KhysDryHull.build(1L, "w", KhysHullAir.scan(1L, blocks), blocks, p -> false, 0.5f, 0f, 0f);
        float[] pos = {100f, 50f, 0f};
        // a quarter turn about y: local +x points at world -z
        float s = (float) Math.sqrt(0.5);
        float[] rot = {0f, s, 0f, s};
        long key = book.keyAt(100.0, 51.0, -2.5, pos, rot);
        assertEquals(BlockPos.asLong(2, 1, 0), key);
        assertEquals(Long.MIN_VALUE, book.keyAt(200.0, 51.0, 0.0, pos, rot));
    }
}
