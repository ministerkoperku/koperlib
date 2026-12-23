package com.koper.koper_lib.api.bigblock;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.ScheduledTickAccess;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * One invisible cell of a big block. Its state holds the offset from the main block, so the
 * main block is found without a block entity. Everything a player does to a part happens to
 * the main block.
 */
public final class KoperBigBlockPart extends Block {
    private static final int R = KoperBigBlocks.REACH;
    // offset from the main block to this part, stored shifted by REACH so it stays positive
    public static final IntegerProperty DX = IntegerProperty.create("dx", 0, 2 * R);
    public static final IntegerProperty DY = IntegerProperty.create("dy", 0, 2 * R);
    public static final IntegerProperty DZ = IntegerProperty.create("dz", 0, 2 * R);

    KoperBigBlockPart(Properties properties) {
        // the shape depends on the main block, so the game must not cache it per state
        super(properties.dynamicShape().noOcclusion().noLootTable().noTerrainParticles()
                .pushReaction(PushReaction.IMMOVEABLE).strength(2f, 6f).sound(SoundType.METAL));
        registerDefaultState(defaultBlockState().setValue(DX, R).setValue(DY, R).setValue(DZ, R));
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(DX, DY, DZ);
    }

    static BlockState pointingAt(BlockPos offset) {
        return KoperBigBlocks.part().defaultBlockState()
                .setValue(DX, offset.getX() + R).setValue(DY, offset.getY() + R).setValue(DZ, offset.getZ() + R);
    }

    public static BlockPos main(BlockPos pos, BlockState state) {
        return pos.offset(R - state.getValue(DX), R - state.getValue(DY), R - state.getValue(DZ));
    }

    private static BlockState mainState(BlockGetter level, BlockPos pos, BlockState state) {
        BlockState main = level.getBlockState(main(pos, state));
        return KoperBigBlocks.isBig(main) ? main : null;
    }

    @Override
    protected RenderShape getRenderShape(BlockState state) {
        return RenderShape.INVISIBLE;
    }

    // outline and picking use the whole model, so the outline drawn around a part is the big block's
    @Override
    protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        BlockState main = mainState(level, pos, state);
        if (main == null) return Shapes.empty();
        VoxelShape outline = KoperBigBlocks.layout(main).outlines().get(pos.subtract(main(pos, state)));
        return outline == null ? Shapes.empty() : outline;
    }

    @Override
    protected VoxelShape getCollisionShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        BlockState main = mainState(level, pos, state);
        if (main == null) return Shapes.empty();
        BlockPos offset = pos.subtract(main(pos, state));
        VoxelShape slice = KoperBigBlocks.layout(main).parts().get(offset);
        return slice == null ? Shapes.empty() : slice;
    }

    @Override
    protected InteractionResult useItemOn(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                          Player player, InteractionHand hand, BlockHitResult hit) {
        BlockState main = mainState(level, pos, state);
        if (main == null) return InteractionResult.TRY_WITH_EMPTY_HAND;
        return main.useItemOn(stack, level, player, hand, hit.withPosition(main(pos, state)));
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        BlockState main = mainState(level, pos, state);
        if (main == null) return InteractionResult.PASS;
        return main.useWithoutItem(level, player, hit.withPosition(main(pos, state)));
    }

    @Override
    protected float getDestroyProgress(BlockState state, Player player, BlockGetter level, BlockPos pos) {
        BlockState main = mainState(level, pos, state);
        return main == null ? 1f : main.getDestroyProgress(player, level, main(pos, state));
    }

    // breaking any cell breaks the main block, which drops its item once and takes the parts with it
    @Override
    public BlockState playerWillDestroy(Level level, BlockPos pos, BlockState state, Player player) {
        BlockState main = mainState(level, pos, state);
        if (main != null && level instanceof ServerLevel server) {
            BlockPos at = main(pos, state);
            main.getBlock().playerWillDestroy(level, at, main, player);
            if (!player.isCreative())
                Block.dropResources(main, level, at, level.getBlockEntity(at), player, player.getMainHandItem());
            server.destroyBlock(at, false, player);
        }
        return super.playerWillDestroy(level, pos, state, player);
    }

    @Override
    protected ItemStack getCloneItemStack(LevelReader level, BlockPos pos, BlockState state, boolean includeData) {
        BlockState main = mainState(level, pos, state);
        return main == null ? ItemStack.EMPTY : main.getCloneItemStack(level, main(pos, state), includeData);
    }

    // a part whose main block went missing without taking it along clears itself on the next update
    @Override
    protected BlockState updateShape(BlockState state, LevelReader level, ScheduledTickAccess ticks, BlockPos pos,
                                     Direction direction, BlockPos neighbourPos, BlockState neighbourState, RandomSource random) {
        return mainState(level, pos, state) == null ? Blocks.AIR.defaultBlockState() : state;
    }

    @Override
    protected boolean canBeReplaced(BlockState state, BlockPlaceContext context) {
        return mainState(context.getLevel(), context.getClickedPos(), state) == null;
    }

    @Override
    protected boolean propagatesSkylightDown(BlockState state) {
        return true;
    }
}
