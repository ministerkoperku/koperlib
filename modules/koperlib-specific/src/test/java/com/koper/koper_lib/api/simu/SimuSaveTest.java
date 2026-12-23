package com.koper.koper_lib.api.simu;

import com.koper.koper_lib.api.simu.core.SimuKeyedNetwork;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SimuSaveTest {
    @Test
    void savedAmountsComeBackAndUnloadedOnesSurviveAnotherSave() {
        SimuKey live = SimuKey.world(new BlockPos(1, 2, 3));
        SimuKey away = SimuKey.of(4, new BlockPos(0, 0, 0));
        SimuKeyedNetwork<SimuKey> before = new SimuKeyedNetwork<>();
        before.put(live, 100, 0);
        before.put(away, 100, 0);
        before.setAmount(live, 30);
        before.setAmount(away, 12);
        SimuSave first = new SimuSave(new net.minecraft.nbt.CompoundTag());
        first.adopt(before);
        var tag = first.write();

        // "restart": only one node is back so far
        SimuKeyedNetwork<SimuKey> after = new SimuKeyedNetwork<>();
        after.put(live, 100, 0);
        SimuSave second = new SimuSave(tag);
        second.adopt(after);
        assertEquals(30, after.amount(live), 1e-9);
        assertTrue(after.isPending(away));

        // saving again before the other node loads must not drop it
        var again = SimuNbt.read(second.write());
        assertEquals(12, again.get(away), 1e-9);
        after.put(away, 100, 0);
        assertEquals(12, after.amount(away), 1e-9);
    }

    @Test
    void anUnadoptedSaveWritesBackWhatItRead() {
        SimuKeyedNetwork<SimuKey> net = new SimuKeyedNetwork<>();
        SimuKey k = SimuKey.world(BlockPos.ZERO);
        net.put(k, 10, 0);
        net.setAmount(k, 5);
        SimuSave s = new SimuSave(new net.minecraft.nbt.CompoundTag());
        s.adopt(net);
        var tag = s.write();
        assertEquals(tag, new SimuSave(tag).write(), "a network that never asked can't wipe its own file");
    }
}
