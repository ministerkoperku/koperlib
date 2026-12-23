package com.koper.koper_lib.physics;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KhysHotAirTest {

    // a 5x5 roof with walls `height` deep hanging under it, a hole in the roof or a floor if asked
    private static List<BlockPos> cup(int height, boolean roofHole, boolean floor) {
        List<BlockPos> out = new ArrayList<>();
        for (int x = 0; x < 5; x++)
            for (int z = 0; z < 5; z++) {
                if (!(roofHole && x == 2 && z == 2)) out.add(new BlockPos(x, height + 1, z));
                if (floor) out.add(new BlockPos(x, 0, z));
                for (int y = 1; y <= height; y++)
                    if (x == 0 || x == 4 || z == 0 || z == 4) out.add(new BlockPos(x, y, z));
            }
        return out;
    }

    @Test
    void aCupMouthDownHoldsItsAir() {
        var env = KhysHotAir.find(cup(2, false, false));
        assertEquals(18, env.cells().size());
        assertEquals(9, env.mouths().size());
        assertTrue(env.mouths().stream().allMatch(p -> p.getY() == 0));
    }

    @Test
    void aHoleInTheRoofLetsItAllOut() {
        assertTrue(KhysHotAir.find(cup(2, true, false)).isEmpty());
    }

    @Test
    void aClosedBoxIsSealedWithNoMouth() {
        var env = KhysHotAir.find(cup(2, false, true));
        assertEquals(18, env.cells().size());
        assertEquals(0, env.mouths().size());
    }

    @Test
    void anOpenTubHoldsNothing() {
        // a tub mouth up: warm air walks out of the top
        List<BlockPos> tub = new ArrayList<>();
        for (BlockPos p : cup(2, false, true)) if (p.getY() != 3) tub.add(p);
        assertTrue(KhysHotAir.find(tub).isEmpty());
    }
}
