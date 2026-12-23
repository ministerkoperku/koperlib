package com.koper.koper_lib.api.attachment;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// a block whose placed state reaches past its own cell (a part mounted on the edge between two cells)
// can stand in the next cell when the one it was aimed into is taken. the rule offers other cells and the
// state it would have there, in order; the first free one wins. the placement, the server's and the
// preview's alike, goes there instead of failing
public final class KoperPlaceRedirect {

    public record Redirect(BlockPos pos, BlockState state) {}

    @FunctionalInterface
    public interface Rule {
        // wanted: the state the block chose for the aimed cell
        List<Redirect> candidates(BlockPlaceContext context, BlockState wanted);
    }

    private static final Map<Block, Rule> RULES = new ConcurrentHashMap<>();
    private static final ThreadLocal<Redirect> FORCED = new ThreadLocal<>();

    private KoperPlaceRedirect() {}

    public static void register(Block block, Rule rule) {
        RULES.put(block, rule);
    }

    public static List<Redirect> candidates(BlockPlaceContext context, BlockState wanted) {
        Rule rule = wanted == null ? null : RULES.get(wanted.getBlock());
        return rule == null ? List.of() : rule.candidates(context, wanted);
    }

    // the first candidate whose cell this level lets the block into
    public static Redirect find(BlockPlaceContext context, BlockState wanted) {
        for (Redirect r : candidates(context, wanted))
            if (context.getLevel().getBlockState(r.pos()).canBeReplaced()) return r;
        return null;
    }

    public static void force(Redirect redirect) {
        FORCED.set(redirect);
    }

    public static BlockState forced(BlockPos pos) {
        Redirect r = FORCED.get();
        return r != null && r.pos().equals(pos) ? r.state() : null;
    }

    public static void clear() {
        FORCED.remove();
    }
}
