package com.koper.koper_lib.api.core;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets a mod move a data-driven block away from its cell depending on what it was placed on. The block
 * declares the state property in its JSON, the rule decides the value and the offset. The model, the
 * outline and the collision all follow, so none of them can drift from the others.
 */
public final class KoperPlacedOffset {
    public interface Rule {
        BlockState placed(BlockState state, BlockPlaceContext context);

        /** The same state standing in its own cell, which is what shapes are looked up with. */
        BlockState rest(BlockState state);

        Vec3 offset(BlockState state);
    }

    private static final Map<Identifier, Rule> RULES = new ConcurrentHashMap<>();

    private KoperPlacedOffset() {}

    public static void register(Identifier block, Rule rule) {
        RULES.put(block, rule);
    }

    /** Whether any mod moves a block at all, so callers on hot paths can skip the lookups. */
    public static boolean any() {
        return !RULES.isEmpty();
    }

    public static Rule rule(Block block) {
        return RULES.isEmpty() ? null : RULES.get(BuiltInRegistries.BLOCK.getKey(block));
    }
}
