package com.koper.koper_lib.kender;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.lighting.LevelLightEngine;

// light for kontra blocks. the render loop used to ask the light engine twice per block per FRAME,
// which on a real ship is a few hundred thousand chunk walks a second for a value that changes at
// most 20 times a second. now it's cached per block and refreshed a slice at a time.
//
// heads up: this only samples the HOST world at the block's transformed position. a torch sitting ON
// the kontra is not a light source in the host light engine, so it currently lights nothing —
// that's the emitter half, see KontraLightSpill.
public final class KontraLightBook {

    // every block refreshed once per this many frames. 8 @ 60fps = ~7/s, faster than tick rate.
    private static final int SLICES = 8;
    private static final int MASK = SLICES - 1;

    private static int frameSlice;
    private static final net.minecraft.core.Direction[] DIRS = net.minecraft.core.Direction.values();
    private static final ThreadLocal<BlockPos.MutableBlockPos> NEIGHBOUR = ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    private static boolean opaqueAt(BlockPos pos) {
        var level = net.minecraft.client.Minecraft.getInstance().level;
        if (level == null) return false;
        var state = level.getBlockState(pos);
        return state.canOcclude() && state.isSolidRender();
    }

    private KontraLightBook() {}

    public static void nextFrame() { frameSlice = (frameSlice + 1) & MASK; }

    // packed light (block<<4 | sky<<20) for one block, straight from cache unless this is its slice
    public static int sample(KenderClientState.KontraRenderData k, int index,
                             LevelLightEngine lightEngine, BlockPos worldPos) {
        int[] cache = k.lightCache;
        if (cache == null || cache.length != k.states.length) {
            cache = new int[k.states.length];
            java.util.Arrays.fill(cache, -1);
            k.lightCache = cache;
        }
        int cached = cache[index];
        if (cached >= 0 && (index & MASK) != frameSlice) return cached;

        var blockLayer = lightEngine.getLayerListener(LightLayer.BLOCK);
        var skyLayer = lightEngine.getLayerListener(LightLayer.SKY);
        int block = blockLayer.getLightValue(worldPos);
        int sky = skyLayer.getLightValue(worldPos);
        // a body cell whose centre sits inside an opaque world block reads 0/0 there: the light engine
        // keeps no light inside solid blocks. a Mechanics Dream bearing rotor is centred half a block
        // into the floor under the bearing, so it was dark by day and did not change at night. vanilla
        // lights a face from the cell in front of it, so take the brightest open neighbour instead
        if (opaqueAt(worldPos)) {
            var n = NEIGHBOUR.get();
            for (net.minecraft.core.Direction d : DIRS) {
                n.setWithOffset(worldPos, d);
                if (opaqueAt(n)) continue;
                block = Math.max(block, blockLayer.getLightValue(n));
                sky = Math.max(sky, skyLayer.getLightValue(n));
            }
        }
        int emit = KontraLightSpill.ownEmission(k, index);
        if (emit > block) block = emit;
        int packed = (block << 4) | (sky << 20);
        cache[index] = packed;
        return packed;
    }

    // block moved / changed -> drop its cached value so the next frame resamples it
    public static void invalidate(KenderClientState.KontraRenderData k, int index) {
        int[] cache = k.lightCache;
        if (cache != null && index >= 0 && index < cache.length) cache[index] = -1;
    }

    public static void invalidateAll(KenderClientState.KontraRenderData k) {
        if (k.lightCache != null) java.util.Arrays.fill(k.lightCache, -1);
    }
}
