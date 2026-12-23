package com.koper.koper_lib.api.core;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * Where a position physically is in the world. A block standing on a physics body keeps running its
 * own code with its address inside the body's grid, far from the world the player sees. Code that
 * teleports a player to its block, or measures how far a player stands from it, has to turn that
 * address into the place the body has now. Positions outside any body come back unchanged, so the
 * call is safe on every block.
 */
public final class KoperPhysicalPos {
    /** Returns the world point for a point inside a body grid, or null when the point is not in one. */
    public interface Provider {
        Vec3 worldPoint(Level level, Vec3 point);
    }

    private static volatile Provider provider;

    private KoperPhysicalPos() {}

    public static void install(Provider value) { provider = value; }

    /** The world point of this point: moved to the body's current place when it lies in a body grid. */
    public static Vec3 worldPoint(Level level, Vec3 point) {
        Provider current = provider;
        Vec3 world = current == null ? null : current.worldPoint(level, point);
        return world != null ? world : point;
    }

    /** The world point of a block's centre. */
    public static Vec3 worldCenter(Level level, BlockPos pos) {
        return worldPoint(level, Vec3.atCenterOf(pos));
    }

    /** The world point of the middle of a block's bottom face, where an entity standing in it has its feet. */
    public static Vec3 worldBottomCenter(Level level, BlockPos pos) {
        return worldPoint(level, Vec3.atBottomCenterOf(pos));
    }
}
