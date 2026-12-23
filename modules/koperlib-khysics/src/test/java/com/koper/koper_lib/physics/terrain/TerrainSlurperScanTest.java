package com.koper.koper_lib.physics.terrain;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

// the palette-classified scan has to hand Rust exactly what the old per-block walk did, bit for bit,
// box for box, in the same order. the old walk lives on here as the reference
class TerrainSlurperScanTest {

    private static boolean booted;

    @BeforeAll
    static void boot() {
        if (booted) return;
        booted = true;
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    static LevelChunkSection section() {
        var states = new PalettedContainer<>(Blocks.AIR.defaultBlockState(),
            Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        return new LevelChunkSection(states, null);
    }

    static LevelChunkSection fill(BlockState... palette) {
        return fill(new Random(7), palette);
    }

    static LevelChunkSection fill(Random rnd, BlockState... palette) {
        var s = section();
        for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++)
            s.setBlockState(x, y, z, palette[rnd.nextInt(palette.length)], false);
        return s;
    }

    // what a section looks like after a save and load: the palette holds only the states stored
    static LevelChunkSection packed(LevelChunkSection fresh) {
        var strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        var states = PalettedContainer.unpack(strategy, fresh.getStates().pack(strategy)).getOrThrow();
        return new LevelChunkSection(states, null);
    }

    static BlockState[] underground() { boot(); return new BlockState[]{
        Blocks.STONE.defaultBlockState(), Blocks.STONE.defaultBlockState(), Blocks.STONE.defaultBlockState(),
        Blocks.DEEPSLATE.defaultBlockState(), Blocks.IRON_ORE.defaultBlockState(), Blocks.COAL_ORE.defaultBlockState(),
        Blocks.ANDESITE.defaultBlockState(), Blocks.GRAVEL.defaultBlockState(), Blocks.DIRT.defaultBlockState()}; }
    static BlockState[] surface() { boot(); return new BlockState[]{
        Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState(),
        Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.DIRT.defaultBlockState(), Blocks.SHORT_GRASS.defaultBlockState(),
        Blocks.WATER.defaultBlockState(), Blocks.OAK_LEAVES.defaultBlockState(), Blocks.POPPY.defaultBlockState(),
        Blocks.ICE.defaultBlockState(), Blocks.SAND.defaultBlockState()}; }
    static BlockState[] village() { boot(); return new BlockState[]{
        Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState(), Blocks.OAK_PLANKS.defaultBlockState(),
        Blocks.OAK_STAIRS.defaultBlockState(), Blocks.OAK_SLAB.defaultBlockState(), Blocks.OAK_FENCE.defaultBlockState(),
        Blocks.COBBLESTONE_WALL.defaultBlockState(), Blocks.GLASS_PANE.defaultBlockState(), Blocks.TORCH.defaultBlockState(),
        Blocks.BAMBOO.defaultBlockState(), Blocks.SCAFFOLDING.defaultBlockState(), Blocks.SLIME_BLOCK.defaultBlockState(),
        Blocks.HONEY_BLOCK.defaultBlockState(), Blocks.WATER.defaultBlockState(), Blocks.CHEST.defaultBlockState(),
        Blocks.SEAGRASS.defaultBlockState(), Blocks.KELP.defaultBlockState(), Blocks.BLUE_ICE.defaultBlockState()}; }
    static BlockState[] sky() { boot(); return new BlockState[]{ Blocks.AIR.defaultBlockState(), Blocks.CAVE_AIR.defaultBlockState(), Blocks.SHORT_GRASS.defaultBlockState()}; }

    @Test
    void matchesReferenceOnTypicalSections() {
        for (var palette : List.of(underground(), surface(), village(), sky()))
            for (int seed = 0; seed < 4; seed++) {
                for (var s : List.of(fill(new Random(seed), palette), packed(fill(new Random(seed), palette))))
                    assertSame(TerrainSlurper.scan(s, EmptyBlockGetter.INSTANCE, 3, 4, -2, -64, 319, null),
                        reference(s, EmptyBlockGetter.INSTANCE, 3, 4, -2, -64, 319, null));
            }
    }

    @Test
    void matchesReferenceAtBuildLimitsAndWithSuppression() {
        var s = packed(fill(underground()));
        Map<Long, Integer> suppressed = new HashMap<>();
        suppressed.put(BlockPos.asLong(3 * 16 + 5, -64 + 2, -2 * 16 + 9), 1);
        suppressed.put(BlockPos.asLong(999, 999, 999), 1); // elsewhere in the level
        // section straddles minY: rows below it must stay empty
        assertSame(TerrainSlurper.scan(s, EmptyBlockGetter.INSTANCE, 3, -4, -2, -60, 319, suppressed),
            reference(s, EmptyBlockGetter.INSTANCE, 3, -4, -2, -60, 319, suppressed));
        var v = fill(village());
        suppressed.put(BlockPos.asLong(3 * 16 + 1, 4 * 16 + 1, -2 * 16 + 1), 2);
        assertSame(TerrainSlurper.scan(v, EmptyBlockGetter.INSTANCE, 3, 4, -2, -64, 319, suppressed),
            reference(v, EmptyBlockGetter.INSTANCE, 3, 4, -2, -64, 319, suppressed));
    }

    @Test
    void uniformSectionsTakeTheShortcutAndStayExact() {
        var stone = packed(fill(Blocks.STONE.defaultBlockState()));
        var scan = TerrainSlurper.scan(stone, EmptyBlockGetter.INSTANCE, 0, 0, 0, -64, 319, null);
        for (long w : scan.bits()) assertEquals(-1L, w);
        assertSame(scan, reference(stone, EmptyBlockGetter.INSTANCE, 0, 0, 0, -64, 319, null));
        var empty = section();
        assertSame(TerrainSlurper.scan(empty, EmptyBlockGetter.INSTANCE, 0, 0, 0, -64, 319, null),
            reference(empty, EmptyBlockGetter.INSTANCE, 0, 0, 0, -64, 319, null));
    }

    static void assertSame(TerrainSlurper.SectionScan a, TerrainSlurper.SectionScan b) {
        assertArrayEquals(b.bits(), a.bits(), "bits");
        assertArrayEquals(b.partial(), a.partial(), "partial");
        assertArrayEquals(b.boxes(), a.boxes(), "boxes");
        assertArrayEquals(b.wet(), a.wet(), "wet");
        assertArrayEquals(b.surfaces(), a.surfaces(), "surfaces");
        assertEquals(b.anyWet(), a.anyWet(), "anyWet");
    }

    // ── the per-block walk TerrainSlurper shipped before the palette pass ──────────────────────
    static TerrainSlurper.SectionScan reference(LevelChunkSection section, BlockGetter level, int sx, int sy, int sz,
                                               int minY, int maxY, Map<Long, Integer> suppressed) {
        int baseY = sy << 4;
        long[] bits = new long[64];
        long[] partial = new long[64];
        float[] boxes = new float[0];
        int boxCount = 0;
        long[] wet  = new long[64];
        boolean anyWet = false;
        float[] surfaces = new float[0];
        int surfaceCount = 0;
        if (!section.hasOnlyAir()) {
            var pos = new BlockPos.MutableBlockPos();
            int bx = sx << 4, bz = sz << 4;
            for (int ly = 0; ly < 16; ly++) {
                int wy = baseY + ly;
                if (wy < minY || wy > maxY) continue;
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        pos.set(bx + lx, wy, bz + lz);
                        BlockState bs = section.getBlockState(lx, ly, lz);
                        int idx = (ly * 16 + lz) * 16 + lx;
                        if (!bs.getFluidState().isEmpty()) { wet[idx >> 6] |= 1L << (idx & 63); anyWet = true; }
                        if (bs.isAir() || (suppressed != null && suppressed.containsKey(pos.asLong()))
                            || bs.getFluidState().isSource() || bs.getCollisionShape(level, pos).isEmpty()) continue;
                        var props = com.koper.koper_lib.physics.weight.KhysWeightBook.get(bs);
                        if (com.koper.koper_lib.physics.weight.KhysBlockSurface.special(props.friction(), props.restitution())) {
                            if ((surfaceCount + 1) * 3 > surfaces.length)
                                surfaces = Arrays.copyOf(surfaces, Math.max(48, surfaces.length * 2));
                            surfaces[surfaceCount * 3] = idx;
                            surfaces[surfaceCount * 3 + 1] = props.friction();
                            surfaces[surfaceCount * 3 + 2] = props.restitution();
                            surfaceCount++;
                        }
                        float[] own = refPartialBoxes(level, pos, bs);
                        if (own == null) { bits[idx >> 6] |= 1L << (idx & 63); continue; }
                        partial[idx >> 6] |= 1L << (idx & 63);
                        int count = own.length / 6;
                        if ((boxCount + count) * 7 > boxes.length)
                            boxes = Arrays.copyOf(boxes, Math.max(boxes.length * 2, (boxCount + count) * 7 + 64));
                        for (int b = 0; b < count; b++) {
                            int at = (boxCount + b) * 7;
                            boxes[at] = idx;
                            System.arraycopy(own, b * 6, boxes, at + 1, 6);
                        }
                        boxCount += count;
                    }
                }
            }
        }
        return new TerrainSlurper.SectionScan(bits, partial, Arrays.copyOf(boxes, boxCount * 7), wet,
            Arrays.copyOf(surfaces, surfaceCount * 3), anyWet);
    }

    static float[] refPartialBoxes(BlockGetter level, BlockPos pos, BlockState bs) {
        var shape = bs.getCollisionShape(level, pos);
        if (shape == net.minecraft.world.phys.shapes.Shapes.block() || Block.isShapeFullBlock(shape)) return null;
        var aabbs = shape.toAabbs();
        if (aabbs.isEmpty() || aabbs.size() > 16) return null;
        float[] out = new float[aabbs.size() * 6];
        for (int i = 0; i < aabbs.size(); i++) {
            var a = aabbs.get(i);
            out[i * 6] = (float)a.minX; out[i * 6 + 1] = (float)a.minY; out[i * 6 + 2] = (float)a.minZ;
            out[i * 6 + 3] = (float)a.maxX; out[i * 6 + 4] = (float)a.maxY; out[i * 6 + 5] = (float)a.maxZ;
        }
        return out;
    }
}
