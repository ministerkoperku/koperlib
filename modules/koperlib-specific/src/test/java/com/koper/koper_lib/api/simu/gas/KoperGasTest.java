package com.koper.koper_lib.api.simu.gas;

import com.koper.koper_lib.api.simu.core.SimuField;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KoperGasTest {
    // a sealed 4x3x4 room from 0,0,0 to 3,2,3
    private static boolean inRoom(long p) {
        int x = SimuField.x(p), y = SimuField.y(p), z = SimuField.z(p);
        return x >= 0 && x < 4 && y >= 0 && y < 3 && z >= 0 && z < 4;
    }

    @Test
    void aSealedRoomKeepsEveryBitAndEvensOut() {
        KoperGas gas = new KoperGas(KoperGasTest::inRoom, p -> 0);
        assertTrue(gas.emit(new BlockPos(0, 0, 0), 48));
        assertFalse(gas.emit(new BlockPos(9, 0, 0), 1), "outside the room is wall");
        for (int i = 0; i < 400; i++) gas.tick();
        assertEquals(48, gas.field().total(), 1e-9);
        assertEquals(1.0, gas.at(new BlockPos(3, 2, 3)), 1e-3, "48 over 48 cells");
    }

    @Test
    void anOpenSkyBleedsItAway() {
        KoperGas gas = new KoperGas(KoperGasTest::inRoom, p -> SimuField.y(p) == 2 ? 0.05 : 0);
        gas.emit(new BlockPos(1, 0, 1), 48);
        for (int i = 0; i < 400; i++) gas.tick();
        assertTrue(gas.field().total() < 5, "most of it left through the top: " + gas.field().total());
    }

    @Test
    void cellsGoAwayWithTheirChunkOnTheNextTick() {
        KoperGas gas = new KoperGas(p -> true, p -> 0);
        gas.emit(new BlockPos(5, 64, 5), 10);        // chunk 0,0
        gas.emit(new BlockPos(-20, 64, 5), 10);      // chunk -2,0
        gas.chunkUnloaded(0, 0);
        assertEquals(10, gas.at(new BlockPos(5, 64, 5)), 1e-9, "not before the tick");
        gas.tick();
        assertEquals(0, gas.at(new BlockPos(5, 64, 5)), 1e-9);
        assertTrue(gas.field().total() > 9.9, "the other chunk keeps its cloud");
    }

    @Test
    void dropChunksTakesManyChunksInOnePass() {
        SimuField f = new SimuField(p -> true).epsilon(0);
        for (int cx = -3; cx <= 3; cx++) f.add(SimuField.pack(cx * 16 + 1, 0, 1), 1);
        LongOpenHashSet gone = new LongOpenHashSet();
        gone.add(SimuField.chunkKey(-3, 0));
        gone.add(SimuField.chunkKey(0, 0));
        gone.add(SimuField.chunkKey(3, 0));
        assertEquals(3, f.dropChunks(gone), 1e-9);
        assertEquals(4, f.cellCount());
    }
}
