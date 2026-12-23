package com.koper.koper_lib.physics.weight;

import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Density of a block that has no pack entry, relative to water (1.0), read from the block's own
 * properties. Minecraft keeps no material, so the sound type stands in for it (mods pick the sound of
 * what their block is made of); a burning block without a known sound is taken as wood-like.
 * Lighter than water floats, heavier sinks. Owner rule 2026-10-29: density from the block's properties.
 */
public final class KhysBlockDensity {

    private KhysBlockDensity() {}

    private static final float WOOD = 0.6f, LIGHT_PLANT = 0.4f, FIBRE = 0.25f, SOIL = 1.6f, STONE = 2.6f,
        GLASS = 2.5f, METAL = 7.8f, DEFAULT = 2.0f, BURNABLE = 0.7f;

    private static final Map<SoundType, Float> BY_SOUND = new IdentityHashMap<>();
    static {
        for (SoundType s : new SoundType[]{SoundType.WOOD, SoundType.BAMBOO_WOOD, SoundType.NETHER_WOOD, SoundType.CHERRY_WOOD,
                SoundType.LADDER, SoundType.SCAFFOLDING, SoundType.BAMBOO, SoundType.CHISELED_BOOKSHELF, SoundType.SHELF,
                SoundType.HANGING_SIGN, SoundType.NETHER_WOOD_HANGING_SIGN, SoundType.BAMBOO_WOOD_HANGING_SIGN,
                SoundType.CHERRY_WOOD_HANGING_SIGN, SoundType.STEM, SoundType.CREAKING_HEART})
            BY_SOUND.put(s, WOOD);
        for (SoundType s : new SoundType[]{SoundType.GRASS, SoundType.WET_GRASS, SoundType.LILY_PAD, SoundType.CROP,
                SoundType.HARD_CROP, SoundType.VINE, SoundType.SWEET_BERRY_BUSH, SoundType.BAMBOO_SAPLING, SoundType.NETHER_WART,
                SoundType.FUNGUS, SoundType.ROOTS, SoundType.WEEPING_VINES, SoundType.TWISTING_VINES, SoundType.NETHER_SPROUTS,
                SoundType.CAVE_VINES, SoundType.SPORE_BLOSSOM, SoundType.AZALEA, SoundType.FLOWERING_AZALEA, SoundType.MOSS_CARPET,
                SoundType.PINK_PETALS, SoundType.LEAF_LITTER, SoundType.MOSS, SoundType.BIG_DRIPLEAF, SoundType.SMALL_DRIPLEAF,
                SoundType.HANGING_ROOTS, SoundType.AZALEA_LEAVES, SoundType.GLOW_LICHEN, SoundType.CHERRY_SAPLING,
                SoundType.CHERRY_LEAVES, SoundType.SHROOMLIGHT, SoundType.WART_BLOCK, SoundType.SHELF_MUSHROOM,
                SoundType.POPLAR_LEAVES, SoundType.RED_SHRUB, SoundType.CACTUS_FLOWER, SoundType.SPONGE, SoundType.DRIED_GHAST})
            BY_SOUND.put(s, LIGHT_PLANT);
        for (SoundType s : new SoundType[]{SoundType.WOOL, SoundType.SNOW, SoundType.POWDER_SNOW, SoundType.COBWEB,
                SoundType.STRAW_BED, SoundType.CANDLE})
            BY_SOUND.put(s, FIBRE);
        for (SoundType s : new SoundType[]{SoundType.GRAVEL, SoundType.SAND, SoundType.SOUL_SAND, SoundType.SOUL_SOIL,
                SoundType.ROOTED_DIRT, SoundType.MUD, SoundType.MUDDY_MANGROVE_ROOTS, SoundType.MANGROVE_ROOTS, SoundType.PACKED_MUD,
                SoundType.SUSPICIOUS_SAND, SoundType.SUSPICIOUS_GRAVEL, SoundType.NYLIUM, SoundType.SCULK, SoundType.SCULK_VEIN,
                SoundType.WET_SPONGE, SoundType.HONEY_BLOCK, SoundType.SLIME_BLOCK, SoundType.FROGSPAWN, SoundType.CORAL_BLOCK,
                SoundType.FROGLIGHT, SoundType.SULFUR, SoundType.POTENT_SULFUR})
            BY_SOUND.put(s, SOIL);
        for (SoundType s : new SoundType[]{SoundType.STONE, SoundType.BASALT, SoundType.NETHERRACK, SoundType.NETHER_BRICKS,
                SoundType.NETHER_ORE, SoundType.NETHER_GOLD_ORE, SoundType.GILDED_BLACKSTONE, SoundType.BONE_BLOCK, SoundType.TUFF,
                SoundType.TUFF_BRICKS, SoundType.POLISHED_TUFF, SoundType.CALCITE, SoundType.DRIPSTONE_BLOCK,
                SoundType.POINTED_DRIPSTONE, SoundType.DEEPSLATE, SoundType.DEEPSLATE_BRICKS, SoundType.DEEPSLATE_TILES,
                SoundType.POLISHED_DEEPSLATE, SoundType.MUD_BRICKS, SoundType.DECORATED_POT, SoundType.DECORATED_POT_CRACKED,
                SoundType.RESIN, SoundType.RESIN_BRICKS, SoundType.SCULK_CATALYST, SoundType.SCULK_SENSOR, SoundType.SCULK_SHRIEKER,
                SoundType.CINNABAR, SoundType.SULFUR_SPIKE, SoundType.ANCIENT_DEBRIS})
            BY_SOUND.put(s, STONE);
        for (SoundType s : new SoundType[]{SoundType.GLASS, SoundType.AMETHYST, SoundType.AMETHYST_CLUSTER,
                SoundType.SMALL_AMETHYST_BUD, SoundType.MEDIUM_AMETHYST_BUD, SoundType.LARGE_AMETHYST_BUD})
            BY_SOUND.put(s, GLASS);
        for (SoundType s : new SoundType[]{SoundType.METAL, SoundType.ANVIL, SoundType.NETHERITE_BLOCK, SoundType.LODESTONE,
                SoundType.CHAIN, SoundType.LANTERN, SoundType.COPPER, SoundType.COPPER_BULB, SoundType.COPPER_GRATE,
                SoundType.COPPER_GOLEM_STATUE, SoundType.TRIAL_SPAWNER, SoundType.VAULT, SoundType.HEAVY_CORE, SoundType.SPAWNER,
                SoundType.IRON})
            BY_SOUND.put(s, METAL);
    }

    /** Density relative to water, and where it came from. */
    public record Density(float value, String from) {}

    public static Density of(BlockState state) {
        Float bySound = BY_SOUND.get(state.getSoundType());
        if (bySound != null) return new Density(bySound, "sound type");
        if (state.ignitedByLava()) return new Density(BURNABLE, "burns, unknown sound");
        return new Density(DEFAULT, "default");
    }
}
