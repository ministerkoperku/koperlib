package com.koper.koper_lib.kender;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KontraAmbientOcclusionTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test void deckDarkensOnlyTheWallCornersThatTouchIt() {
        var oak = Blocks.OAK_PLANKS.defaultBlockState();
        var blocks = Map.of(new BlockPos(0, 0, 1), oak, new BlockPos(1, 0, 1), oak);
        var sample = new BlockPos.MutableBlockPos();
        assertEquals(2, KontraAmbientOcclusion.corner(blocks, sample, 0, 1, 0, Direction.SOUTH, 1, 0, 1));
        assertEquals(2, KontraAmbientOcclusion.corner(blocks, sample, 1, 1, 0, Direction.SOUTH, 0, 0, 1));
        assertEquals(0, KontraAmbientOcclusion.corner(blocks, sample, 0, 1, 0, Direction.SOUTH, 1, 1, 1));
    }

    @Test void concaveCornersAreDarkestAndGlassDoesNotOcclude() {
        var oak = Blocks.OAK_PLANKS.defaultBlockState();
        var sample = new BlockPos.MutableBlockPos();
        var corner = Map.of(new BlockPos(1, 1, 0), oak, new BlockPos(0, 1, 1), oak);
        assertEquals(3, KontraAmbientOcclusion.corner(corner, sample, 0, 0, 0, Direction.UP, 1, 1, 1));
        var glass = Map.of(new BlockPos(1, 1, 0), Blocks.GLASS.defaultBlockState());
        assertEquals(0, KontraAmbientOcclusion.corner(glass, sample, 0, 0, 0, Direction.UP, 1, 1, 1));
    }

    @Test void vertexTintKeepsOpenSurfacesAndSoftensOccludedOnes() {
        assertEquals(255, KontraAmbientOcclusion.tint(255, 0));
        assertEquals(235, KontraAmbientOcclusion.tint(255, 2));
        assertEquals(225, KontraAmbientOcclusion.tint(255, 3));
    }

    @Test void smallBentDeckUsesCornerShadingAndAThinStraightBodyStaysCheap() {
        var oak = Blocks.OAK_PLANKS.defaultBlockState();
        assertTrue(KontraAmbientOcclusion.hasInsideCorner(Map.of(BlockPos.ZERO, oak,
            new BlockPos(0, 0, 1), oak, new BlockPos(0, 1, 0), oak)));
        assertFalse(KontraAmbientOcclusion.hasInsideCorner(Map.of(BlockPos.ZERO, oak,
            new BlockPos(0, 0, 1), oak, new BlockPos(0, 0, 2), oak)));
    }
}
