package com.koper.koper_lib.kender;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Map;

final class KontraAmbientOcclusion {
    private static final Direction[] DIRECTIONS = Direction.values();

    private KontraAmbientOcclusion() {}

    static boolean hasInsideCorner(Map<BlockPos, BlockState> blocks) {
        if (blocks.size() < 3) return false;
        BlockPos.MutableBlockPos sample = new BlockPos.MutableBlockPos();
        for (var entry : blocks.entrySet()) {
            if (!entry.getValue().isSolidRender()) continue;
            BlockPos pos = entry.getKey();
            for (Direction first : DIRECTIONS) {
                if (!solid(blocks, sample.setWithOffset(pos, first))) continue;
                for (Direction second : DIRECTIONS) {
                    if (second.getAxis().ordinal() <= first.getAxis().ordinal()) continue;
                    if (solid(blocks, sample.setWithOffset(pos, second))
                        && !solid(blocks, sample.move(first))) return true;
                }
            }
        }
        return false;
    }

    static int corner(Map<BlockPos, BlockState> blocks, BlockPos.MutableBlockPos sample, int x, int y, int z,
                      Direction face, float vx, float vy, float vz) {
        x += face.getStepX();
        y += face.getStepY();
        z += face.getStepZ();
        int dx = vx < 0.5f ? -1 : 1;
        int dy = vy < 0.5f ? -1 : 1;
        int dz = vz < 0.5f ? -1 : 1;
        return switch (face.getAxis()) {
            case X -> cornerOcclusion(blocks, sample, x, y, z, 0, dy, 0, 0, 0, dz);
            case Y -> cornerOcclusion(blocks, sample, x, y, z, dx, 0, 0, 0, 0, dz);
            case Z -> cornerOcclusion(blocks, sample, x, y, z, dx, 0, 0, 0, dy, 0);
        };
    }

    private static int cornerOcclusion(Map<BlockPos, BlockState> blocks, BlockPos.MutableBlockPos sample,
                                       int x, int y, int z, int ax, int ay, int az, int bx, int by, int bz) {
        boolean sideA = solid(blocks, sample.set(x + ax, y + ay, z + az));
        boolean sideB = solid(blocks, sample.set(x + bx, y + by, z + bz));
        if (sideA && sideB) return 3;
        boolean diagonal = solid(blocks, sample.set(x + ax + bx, y + ay + by, z + az + bz));
        return (sideA || sideB ? 1 : 0) + (diagonal ? 1 : 0);
    }

    private static boolean solid(Map<BlockPos, BlockState> blocks, BlockPos position) {
        BlockState state = blocks.get(position);
        return state != null && state.isSolidRender();
    }

    static int tint(int channel, int occlusion) {
        return (channel * (256 - occlusion * 10) + 128) >> 8;
    }
}
