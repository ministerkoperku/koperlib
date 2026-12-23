package com.koper.koper_lib.api.simu;

import com.koper.koper_lib.api.simu.core.SimuField;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SimuPackingMatchesBlockPosTest {
    @Test
    void fieldPackingIsBlockPosAsLong() {
        for (int[] c : new int[][]{{0, 0, 0}, {-1, -64, -1}, {29_999_999, 319, -29_999_999}, {12, -2048, 7}}) {
            assertEquals(BlockPos.asLong(c[0], c[1], c[2]), SimuField.pack(c[0], c[1], c[2]));
        }
    }

    @Test
    void fieldChunkKeyIsChunkPosPack() {
        for (int[] c : new int[][]{{0, 0}, {-1, -1}, {1_874_999, -1_874_999}, {-7, 12}}) {
            assertEquals(net.minecraft.world.level.ChunkPos.pack(c[0], c[1]), SimuField.chunkKey(c[0], c[1]));
        }
    }
}
