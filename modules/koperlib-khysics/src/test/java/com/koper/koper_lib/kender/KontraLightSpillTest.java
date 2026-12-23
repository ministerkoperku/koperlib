package com.koper.koper_lib.kender;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class KontraLightSpillTest {
    @Test void worldLightMatchesAcrossAdjacentHullSections() {
        var dim = new KontraHull.HostLight(2, 0xD0B09070, 0xF0E0D0C0);
        var bright = new KontraHull.HostLight(14, 0x0D0B0907, 0x0F0E0D0C);
        assertNotEquals(dim.packedAt(7.5f, 7.5f, 7.5f), bright.packedAt(7.5f, 7.5f, 7.5f));
        int boundary = dim.packedAt(15.5f, 7.5f, 7.5f);
        assertEquals(10, boundary >> 4 & 15);
        assertEquals(14, boundary >> 20 & 15);
        assertEquals(boundary, bright.packedAt(-0.5f, 7.5f, 7.5f));
    }

    @Test void fenceLetsTorchLightReachTheFloor() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        int[] locals = {0, 0, 0, 0, 1, 0, 1, 1, 0};
        var air = new Long2ByteOpenHashMap();
        boolean[] opaque = {
            KontraLightSpill.blocksLocalLight(Blocks.OAK_PLANKS.defaultBlockState()),
            KontraLightSpill.blocksLocalLight(Blocks.OAK_FENCE.defaultBlockState()),
            KontraLightSpill.blocksLocalLight(Blocks.TORCH.defaultBlockState())
        };
        KontraLightSpill.flood(locals, new int[]{0, 0, 14}, opaque, air);
        assertEquals(13, air.get(BlockPos.asLong(0, 1, 0)), "the fence cell above the planks should carry the torch light");
        assertEquals(0, air.get(BlockPos.asLong(0, 0, 0)), "full planks should still block the torch light");
    }

    // 9x1x9 stone deck at y=0 with a torch (14) standing on its middle at y=1
    private static byte[] deckWithTorch(int[][] extra, int[] extraEmission, boolean[] extraOpaque) {
        int deck = 81, n = deck + 1 + extra.length;
        int[] locals = new int[n * 3];
        int[] emission = new int[n];
        boolean[] opaque = new boolean[n];
        int i = 0;
        for (int x = -4; x <= 4; x++) for (int z = -4; z <= 4; z++, i++) {
            locals[i * 3] = x; locals[i * 3 + 2] = z; opaque[i] = true;
        }
        locals[i * 3 + 1] = 1; emission[i] = 14; i++;
        for (int e = 0; e < extra.length; e++, i++) {
            locals[i * 3] = extra[e][0]; locals[i * 3 + 1] = extra[e][1]; locals[i * 3 + 2] = extra[e][2];
            emission[i] = extraEmission[e]; opaque[i] = extraOpaque[e];
        }
        return KontraLightSpill.flood(locals, emission, opaque);
    }

    private static int deckIndex(int x, int z) { return (x + 4) * 9 + (z + 4); }

    @Test void torchLightsTheDeckAroundItThroughAir() {
        byte[] light = deckWithTorch(new int[0][], new int[0], new boolean[0]);
        assertEquals(14, light[81], "torch keeps its own emission");
        assertEquals(14, light[deckIndex(0, 0)], "block under the torch takes the torch cell light on its top face");
        assertEquals(13, light[deckIndex(1, 0)], "deck block next to the torch was dark, the light never left the torch");
        assertEquals(10, light[deckIndex(4, 0)]);
        assertEquals(7, light[deckIndex(4, 3)], "light walks around through air like vanilla, manhattan falloff");
    }

    @Test void opaqueWallStopsLightButIsLitOnItsFace() {
        // a stone wall column at x=2 from y=1 to y=3 across the whole deck width
        int[][] wall = new int[27][];
        for (int z = -4, w = 0; z <= 4; z++) for (int y = 1; y <= 3; y++) wall[w++] = new int[]{2, y, z};
        boolean[] op = new boolean[27];
        java.util.Arrays.fill(op, true);
        byte[] light = deckWithTorch(wall, new int[27], op);
        assertEquals(13, light[82 + 0 * 3 + 0 + 4 * 3], "wall face next to the torch row");
        assertTrue(light[deckIndex(3, 0)] < light[deckIndex(1, 0)], "light passed straight through an opaque wall");
    }

    @Test void noEmittersMeansNoOwnLight() {
        int[] locals = {0, 0, 0, 1, 0, 0};
        byte[] light = KontraLightSpill.flood(locals, new int[2], new boolean[]{true, true});
        assertEquals(0, light[0]);
        assertEquals(0, light[1]);
    }

    @Test void closedHullLightsOnlyTheInsideOfItsWall() {
        int[] locals = new int[100 * 3];
        boolean[] opaque = new boolean[100];
        int[] emission = new int[100];
        int index = 0;
        int wall = -1;
        for (int x = 0; x < 5; x++) {
            for (int y = 0; y < 5; y++) {
                for (int z = 0; z < 5; z++) {
                    boolean shell = x == 0 || x == 4 || y == 0 || y == 4 || z == 0 || z == 4;
                    boolean stand = x == 2 && y == 1 && z == 2;
                    boolean torch = x == 2 && y == 2 && z == 2;
                    if (!shell && !stand && !torch) continue;
                    locals[index * 3] = x;
                    locals[index * 3 + 1] = y;
                    locals[index * 3 + 2] = z;
                    opaque[index] = !torch;
                    if (torch) emission[index] = 14;
                    if (x == 0 && y == 2 && z == 2) wall = index;
                    index++;
                }
            }
        }
        var air = new Long2ByteOpenHashMap();
        byte[] cellLight = KontraLightSpill.flood(locals, emission, opaque, air);
        assertEquals(13, KontraLightSpill.bakedFaceLight(air, 0, 2, 2, Direction.EAST, 0, cellLight[wall], true));
        assertEquals(0, KontraLightSpill.bakedFaceLight(air, 0, 2, 2, Direction.WEST, 0, cellLight[wall], true));
        assertWithTorchDoesNotLeakAtCorners(air);
    }

    private static void assertWithTorchDoesNotLeakAtCorners(Long2ByteOpenHashMap air) {
        for (int y = 0; y < 2; y++)
            for (int z = 0; z < 2; z++) {
                assertEquals(0, KontraLightSpill.bakedCornerLight(air, 0, 2, 2, Direction.WEST, 0, y, z, 0));
                assertTrue(KontraLightSpill.bakedCornerLight(air, 0, 2, 2, Direction.EAST, 1, y, z, 0) >= 10);
            }
    }

    @Test void adjoiningFloorFacesShareCornerLight() {
        var air = new Long2ByteOpenHashMap();
        for (int x = -1; x <= 2; x++)
            for (int z = -1; z <= 1; z++)
                air.put(BlockPos.asLong(x, 1, z), (byte) (14 - 2 * Math.abs(x) - Math.abs(z)));
        int near = KontraLightSpill.bakedCornerLight(air, 0, 0, 0, Direction.UP, 0, 1, 0, 0);
        int left = KontraLightSpill.bakedCornerLight(air, 0, 0, 0, Direction.UP, 1, 1, 0, 0);
        int right = KontraLightSpill.bakedCornerLight(air, 1, 0, 0, Direction.UP, 0, 1, 0, 0);
        int far = KontraLightSpill.bakedCornerLight(air, 1, 0, 0, Direction.UP, 1, 1, 0, 0);
        assertEquals(left, right);
        assertEquals(near, left);
        assertTrue(far < right);
    }

    @Test void coarseFaceKeepsTheFullMeshLightAtEachCorner() {
        var air = new Long2ByteOpenHashMap();
        for (int x = -3; x <= 2; x++)
            for (int z = -1; z <= 2; z++)
                air.put(BlockPos.asLong(x, 5, z), (byte)(14 - Math.abs(x + 2) - Math.abs(z)));
        float[] top = {0, 1, 0, 1, 1, 0, 1, 1, 1, 0, 1, 1};
        int coarse = KontraLightSpill.coarseFaceLight(air, -2, 3, 0, 4, 2, 2, Direction.UP, top, 0);
        int near = KontraLightSpill.bakedCornerLight(air, -2, 4, 0, Direction.UP, 0, 1, 0, 0);
        int far = KontraLightSpill.bakedCornerLight(air, 1, 4, 0, Direction.UP, 1, 1, 0, 0);
        assertEquals(near, coarse & 15);
        assertEquals(far, coarse >> 4 & 15);
        assertTrue(near > far && far > 0);

        float[] bottom = {0, 0, 0, 1, 0, 0, 1, 0, 1, 0, 0, 1};
        assertEquals(0, KontraLightSpill.coarseFaceLight(air, -2, 3, 0, 4, 2, 2, Direction.DOWN, bottom, 0));
    }
}
