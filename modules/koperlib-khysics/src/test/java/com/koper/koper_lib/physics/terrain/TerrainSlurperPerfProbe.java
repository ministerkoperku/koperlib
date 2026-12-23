package com.koper.koper_lib.physics.terrain;

import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.Random;

// section upload cost, old per-block walk vs palette pass. run: ./gradlew :koperlib-khysics:probeTerrainSlurperPerf
public final class TerrainSlurperPerfProbe {
    public static void main(String[] args) {
        TerrainSlurperScanTest.boot();
        run("underground", TerrainSlurperScanTest.underground());
        runPacked("underground", TerrainSlurperScanTest.underground());
        runPacked("surface", TerrainSlurperScanTest.surface());
        runPacked("sky", TerrainSlurperScanTest.sky());
        run("stone-only", new net.minecraft.world.level.block.state.BlockState[]{net.minecraft.world.level.block.Blocks.STONE.defaultBlockState()});
        run("surface", TerrainSlurperScanTest.surface());
        run("village", TerrainSlurperScanTest.village());
        run("sky", TerrainSlurperScanTest.sky());
    }

    static void run(String name, net.minecraft.world.level.block.state.BlockState[] palette) {
        LevelChunkSection[] sections = new LevelChunkSection[64];
        for (int i = 0; i < sections.length; i++) sections[i] = TerrainSlurperScanTest.fill(new Random(i), palette);
        time(name + "/fresh", sections);
    }

    static void runPacked(String name, net.minecraft.world.level.block.state.BlockState[] palette) {
        LevelChunkSection[] sections = new LevelChunkSection[64];
        for (int i = 0; i < sections.length; i++)
            sections[i] = TerrainSlurperScanTest.packed(TerrainSlurperScanTest.fill(new Random(i), palette));
        time(name + "/saved", sections);
    }

    static void time(String name, LevelChunkSection[] sections) {
        long sink = 0;
        // warm both paths well past C2
        for (int r = 0; r < 300; r++) for (var s : sections) {
            sink += TerrainSlurperScanTest.reference(s, EmptyBlockGetter.INSTANCE, 1, 2, 3, -64, 319, null).bits()[5];
            sink += TerrainSlurper.scan(s, EmptyBlockGetter.INSTANCE, 1, 2, 3, -64, 319, null).bits()[5];
        }
        double ref = Double.MAX_VALUE, neu = Double.MAX_VALUE;
        for (int round = 0; round < 7; round++) {
            long t0 = System.nanoTime();
            for (int r = 0; r < 100; r++) for (var s : sections)
                sink += TerrainSlurperScanTest.reference(s, EmptyBlockGetter.INSTANCE, 1, 2, 3, -64, 319, null).bits()[5];
            long t1 = System.nanoTime();
            for (int r = 0; r < 100; r++) for (var s : sections)
                sink += TerrainSlurper.scan(s, EmptyBlockGetter.INSTANCE, 1, 2, 3, -64, 319, null).bits()[5];
            long t2 = System.nanoTime();
            ref = Math.min(ref, (t1 - t0) / 6400.0 / 1000.0);
            neu = Math.min(neu, (t2 - t1) / 6400.0 / 1000.0);
        }
        System.out.printf("TERRAIN_SLURP %-18s old=%8.2f us/section new=%8.2f us/section speedup=%6.1fx (sink %d)%n",
            name, ref, neu, ref / neu, sink & 1);
    }
}
