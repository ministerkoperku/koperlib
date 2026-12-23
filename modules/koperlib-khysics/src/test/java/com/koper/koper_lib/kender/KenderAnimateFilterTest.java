package com.koper.koper_lib.kender;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KenderAnimateFilterTest {
    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void onlyBlocksThatCanMakeParticlesCount() {
        assertTrue(KenderClientState.animates(Blocks.TORCH.defaultBlockState()), "torch smokes");
        assertTrue(KenderClientState.animates(Blocks.WATER.defaultBlockState()), "fluids drip");
        assertFalse(KenderClientState.animates(Blocks.OAK_PLANKS.defaultBlockState()), "planks never animate");
        assertFalse(KenderClientState.animates(Blocks.IRON_BLOCK.defaultBlockState()));
        assertFalse(KenderClientState.animates(Blocks.AIR.defaultBlockState()));
    }
}
