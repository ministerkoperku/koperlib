package com.koper.koper_lib.api.simu;

import com.koper.koper_lib.api.simu.core.SimuKeyedNetwork;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SimuChunksTest {
    @Test
    void unloadingAChunkParksOnlyItsNodesAndPutBringsThemBack() {
        SimuKeyedNetwork<SimuKey> net = new SimuKeyedNetwork<>();
        SimuChunks chunks = new SimuChunks(net);
        SimuKey a = SimuKey.world(new BlockPos(3, 64, 3));      // chunk 0,0
        SimuKey b = SimuKey.world(new BlockPos(-1, 64, 3));     // chunk -1,0. negative coords, the classic
        SimuKey onBody = SimuKey.of(7, new BlockPos(3, 64, 3));
        for (SimuKey k : new SimuKey[]{a, b, onBody}) { net.put(k, 100, 0); chunks.placed(k); }
        net.setAmount(a, 40);
        net.setInflow(a, 2);
        assertEquals(2, chunks.trackedChunks());

        assertEquals(1, chunks.unloadChunk(0, 0));
        assertFalse(net.contains(a));
        assertTrue(net.isPending(a));
        assertTrue(net.contains(b));
        assertTrue(net.contains(onBody), "body nodes don't live in chunks");
        assertEquals(0, chunks.unloadChunk(0, 0), "already gone");

        net.put(a, 100, 0);
        assertEquals(40, net.amount(a), 1e-9);
        net.tick();
        assertTrue(net.amount(a) > 40, "inflow came back with the node");
    }

    @Test
    void brokenBlocksStopBeingTracked() {
        SimuKeyedNetwork<SimuKey> net = new SimuKeyedNetwork<>();
        SimuChunks chunks = new SimuChunks(net);
        SimuKey a = SimuKey.world(new BlockPos(20, 64, 20));
        net.put(a, 100, 0);
        chunks.placed(a);
        chunks.removed(a);
        net.remove(a);
        assertEquals(0, chunks.trackedChunks());
        assertEquals(0, chunks.unloadChunk(1, 1));
        assertFalse(net.isPending(a));
    }
}
