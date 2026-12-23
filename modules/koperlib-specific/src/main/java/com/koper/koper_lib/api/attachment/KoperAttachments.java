package com.koper.koper_lib.api.attachment;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

public final class KoperAttachments {

    private static final Map<Block, Function<BlockState, List<KoperAttachmentPoint>>> POINTS =
        new ConcurrentHashMap<>();
    private static final Map<Identifier, Function<BlockState, List<KoperAttachmentPoint>>> POINT_IDS =
        new ConcurrentHashMap<>();
    private static final Set<Item> TOOLS = ConcurrentHashMap.newKeySet();
    private static final Set<Identifier> TOOL_IDS = ConcurrentHashMap.newKeySet();
    private static final Set<Item> PLACEMENT_ITEMS = ConcurrentHashMap.newKeySet();
    private static final Set<Item> ROTATABLE_PLACEMENT_ITEMS = ConcurrentHashMap.newKeySet();
    private static final Set<Identifier> PLACEMENT_ITEM_IDS = ConcurrentHashMap.newKeySet();
    private static final Set<Identifier> ROTATABLE_PLACEMENT_ITEM_IDS = ConcurrentHashMap.newKeySet();

    private KoperAttachments() {}

    public static void register(Block block, Function<BlockState, List<KoperAttachmentPoint>> points) {
        POINTS.put(block, points);
    }

    public static void register(Identifier blockId, Function<BlockState, List<KoperAttachmentPoint>> points) {
        POINT_IDS.put(blockId, points);
    }

    public static void registerTool(Item item) {
        TOOLS.add(item);
    }

    public static void registerTool(Identifier itemId) {
        TOOL_IDS.add(itemId);
    }

    public static boolean isTool(Item item) {
        return TOOLS.contains(item) || TOOL_IDS.contains(BuiltInRegistries.ITEM.getKey(item));
    }

    public static void registerPlacementItem(Item item) {
        registerPlacementItem(item, true);
    }

    public static void registerPlacementItem(Item item, boolean rotatable) {
        PLACEMENT_ITEMS.add(item);
        if (rotatable) ROTATABLE_PLACEMENT_ITEMS.add(item);
        else ROTATABLE_PLACEMENT_ITEMS.remove(item);
    }

    public static void registerPlacementItem(Identifier itemId) {
        registerPlacementItem(itemId, true);
    }

    public static void registerPlacementItem(Identifier itemId, boolean rotatable) {
        PLACEMENT_ITEM_IDS.add(itemId);
        if (rotatable) ROTATABLE_PLACEMENT_ITEM_IDS.add(itemId);
        else ROTATABLE_PLACEMENT_ITEM_IDS.remove(itemId);
    }

    // client checks that hide the placement preview this frame: a mod placing the same item its own way
    // (a tiny piece on a logic panel) draws its own ghost and must not get a second one beside it
    private static final List<java.util.function.Predicate<net.minecraft.world.item.ItemStack>> PREVIEW_VETOES =
        new java.util.concurrent.CopyOnWriteArrayList<>();

    /** while veto answers true for the held stack, no placement preview is drawn for it */
    public static void vetoPlacementPreview(java.util.function.Predicate<net.minecraft.world.item.ItemStack> veto) {
        PREVIEW_VETOES.add(veto);
    }

    public static boolean placementPreviewVetoed(net.minecraft.world.item.ItemStack held) {
        for (var veto : PREVIEW_VETOES) {
            try {
                if (veto.test(held)) return true;
            } catch (RuntimeException broken) {
                // one mod's broken check must not kill every preview
            }
        }
        return false;
    }

    /**
     * An extra block the placement brings along. {@code offset} is the cell it needs free, relative to
     * the placed cell; {@code shift} moves only the drawing, for parts that get nudged after they spawn.
     */
    public record PreviewPart(net.minecraft.core.BlockPos offset, net.minecraft.world.level.block.state.BlockState state,
                              net.minecraft.world.phys.Vec3 shift) {
        public PreviewPart(net.minecraft.core.BlockPos offset, net.minecraft.world.level.block.state.BlockState state) {
            this(offset, state, net.minecraft.world.phys.Vec3.ZERO);
        }
    }

    // blocks a placement spawns next to itself (a lift's platform above its foot). the preview draws them
    // too, or the ghost shows half the thing and lies about whether it fits
    private static final List<java.util.function.Function<net.minecraft.world.level.block.state.BlockState, List<PreviewPart>>>
        PREVIEW_PARTS = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** parts answers the companion blocks for a placed state, or an empty list */
    public static void addPreviewParts(
            java.util.function.Function<net.minecraft.world.level.block.state.BlockState, List<PreviewPart>> parts) {
        PREVIEW_PARTS.add(parts);
    }

    public static List<PreviewPart> previewParts(net.minecraft.world.level.block.state.BlockState placed) {
        List<PreviewPart> out = new java.util.ArrayList<>();
        for (var source : PREVIEW_PARTS) {
            try {
                var parts = source.apply(placed);
                if (parts != null) out.addAll(parts);
            } catch (RuntimeException broken) {
                // same deal as the vetoes: one broken mod keeps its own parts, everyone else keeps theirs
            }
        }
        return out;
    }

    public static boolean hasPlacementPreview(Item item) {
        return PLACEMENT_ITEMS.contains(item)
            || PLACEMENT_ITEM_IDS.contains(BuiltInRegistries.ITEM.getKey(item));
    }

    public static boolean rotatesPlacement(Item item) {
        return ROTATABLE_PLACEMENT_ITEMS.contains(item)
            || ROTATABLE_PLACEMENT_ITEM_IDS.contains(BuiltInRegistries.ITEM.getKey(item));
    }

    public static List<KoperAttachmentPoint> points(BlockState state) {
        Function<BlockState, List<KoperAttachmentPoint>> provider = POINTS.get(state.getBlock());
        if (provider == null) provider = POINT_IDS.get(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
        return provider == null ? List.of() : List.copyOf(provider.apply(state));
    }

    public static KoperAttachmentPoint closest(BlockState state, Vec3 localHit, double radius) {
        KoperAttachmentPoint best = null;
        double bestDistance = radius * radius;
        for (KoperAttachmentPoint point : points(state)) {
            double distance = point.position().distanceToSqr(localHit);
            if (distance <= bestDistance) {
                best = point;
                bestDistance = distance;
            }
        }
        return best;
    }
}
