package com.koper.koper_lib.physics;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KhysHullAirTest {

    // a 5x5 floor with walls `height` high around it, a lid on top if asked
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

    private static KhysHullAir.Air find(List<BlockPos> blocks) {
        return KhysHullAir.find(1L, blocks, pos -> new float[]{pos.getX() + 10f, pos.getY() - 0.5f, pos.getZ()});
    }

    @Test
    void anOpenTubHoldsTheAirBelowItsRim() {
        var air = find(tub(2, false));
        assertEquals(18, air.cells().length / 3);
        assertEquals(9, air.mouths().length / 3);
        // body offsets: the local cell moved by the shift every block of the body has
        assertEquals(11f, air.cells()[0]);
        assertEquals(0.5f, air.cells()[1]);
        assertEquals(2.5f, air.mouths()[1]);
    }

    @Test
    void aHoleInTheBottomLetsAllOfItOut() {
        var blocks = tub(2, false);
        blocks.remove(new BlockPos(2, 0, 2));
        assertEquals(0, find(blocks).cells().length);
    }

    @Test
    void aHoleInAWallKeepsOnlyTheAirBelowIt() {
        var blocks = tub(2, false);
        blocks.remove(new BlockPos(0, 2, 2));
        var air = find(blocks);
        assertEquals(9, air.cells().length / 3);
        assertEquals(9, air.mouths().length / 3);
    }

    @Test
    void aClosedBoxIsSealed() {
        var air = find(tub(2, true));
        assertEquals(18, air.cells().length / 3);
        assertEquals(0, air.mouths().length);
    }

    @Test
    void aFlatRaftHoldsNothing() {
        assertEquals(0, find(tub(0, false)).cells().length);
    }
}
