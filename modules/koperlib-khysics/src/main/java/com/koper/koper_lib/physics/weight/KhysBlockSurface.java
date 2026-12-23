package com.koper.koper_lib.physics.weight;

import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * How a block's surface grips and bounces when the pack does not say, read from what the block already
 * tells vanilla entities. Ice, packed ice and blue ice slide, slime bounces, a bed springs a little,
 * honey and soul sand grip. A modded block that sets its own slipperiness or extends SlimeBlock gets the
 * same treatment without a pack entry.
 */
public final class KhysBlockSurface {

    private KhysBlockSurface() {}

    /** Vanilla's plain slipperiness; every ordinary block has it. */
    private static final float PLAIN_SLIP = 0.6f;

    /**
     * Coulomb friction for the solver. Vanilla's {@code getFriction} is slipperiness: the share of
     * speed an entity keeps per tick, 0.6 on ground, 0.98 on ice, 0.989 on blue ice. Ground maps to the
     * default 0.6 and the speed left over shrinks it, so ice ends near 0.03 and blue ice near 0.017.
     * A block that slows walking (honey, soul sand at 0.4) grips harder by the same factor.
     */
    public static float friction(BlockState state) {
        Block block = state.getBlock();
        float slip = block.getFriction();
        float friction = KhysBlockProps.DEFAULT.friction();
        if (slip > PLAIN_SLIP) friction *= Math.max(0f, 1f - slip) / (1f - PLAIN_SLIP);
        float speed = block.getSpeedFactor();
        if (speed > 0f && speed < 1f) friction /= speed;
        return Math.max(0.005f, Math.min(4f, friction));
    }

    /** Bounciness: slime throws back most of the fall like it does for mobs, a bed two thirds. */
    public static float restitution(BlockState state) {
        Block block = state.getBlock();
        if (block instanceof SlimeBlock) return 0.85f;
        if (block instanceof BedBlock) return 0.66f;
        return KhysBlockProps.DEFAULT.restitution();
    }

    /**
     * Whether the world's copy of this block needs its own surface in the physics terrain. Plain ground
     * is one shared value; only surfaces a body would notice are sent (the thresholds match the engine's
     * mix in world.rs: below 0.25 slides, from 0.6 bounces).
     */
    public static boolean special(float friction, float restitution) {
        return friction < 0.25f || friction > 1.0f || restitution >= 0.6f;
    }
}
