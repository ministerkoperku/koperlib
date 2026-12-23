package com.koper.koper_lib.kender;

import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Map;

// MovingBlockRenderState subclass that returns actual neighbor states for face culling
// blockPos = WORLD position (for correct light lookup), localPos kept separately for neighbor culling
// called by ModelBlockRenderer when cull=true (enabled via MovingBlockCullMixin)
class KontraMovingBlockState extends MovingBlockRenderState
        implements com.koper.koper_lib.api.core.KenderMovingBlockContext {

    private static final boolean CREATE_LOADED =
        net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("create");

    private Map<BlockPos, BlockState> localMap;
    private Map<BlockPos, BlockEntity> localBlockEntities = Map.of();
    private BlockPos localPos; // local offset inside kontraktion
    private long kontraId = -1L;

    private net.minecraft.nbt.CompoundTag localData;

    KontraMovingBlockState kontra(long id) { this.kontraId = id; return this; }
    KontraMovingBlockState data(net.minecraft.nbt.CompoundTag tag) { this.localData = tag; return this; }

    @Override
    public net.minecraft.nbt.CompoundTag kenderLocalData() { return localData; }
    long kontraId()   { return kontraId; }
    BlockPos localPos() { return localPos; }

    KontraMovingBlockState() {
        reset(BlockPos.ZERO, BlockPos.ZERO, Blocks.AIR.defaultBlockState(), Map.of(), Map.of());
    }

    KontraMovingBlockState(BlockPos localPos, BlockPos worldPos, BlockState state,
                           Map<BlockPos, BlockState> localMap, Map<BlockPos, BlockEntity> blockEntities) {
        reset(localPos, worldPos, state, localMap, blockEntities);
    }

    private final BlockPos.MutableBlockPos ownLocal = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos ownWorld = new BlockPos.MutableBlockPos();
    // lookup scratch — map keys compare by coords, so a mutable is a fine probe as long as we never
    // hand it out. create's connected textures ask about a dozen cells per block per frame.
    private final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();

    // pooled variant — copies coords into positions this instance owns, so the caller's scratch
    // pos is free to move on. saves two BlockPos allocs per block per frame on the CPU fallback.
    KontraMovingBlockState resetOwned(BlockPos local, BlockPos world, BlockState state,
                                      Map<BlockPos, BlockState> localMap, Map<BlockPos, BlockEntity> blockEntities) {
        ownLocal.set(local);
        ownWorld.set(world);
        return reset(ownLocal, ownWorld, state, localMap, blockEntities);
    }

    KontraMovingBlockState reset(BlockPos localPos, BlockPos worldPos, BlockState state,
                                 Map<BlockPos, BlockState> localMap, Map<BlockPos, BlockEntity> blockEntities) {
        this.blockPos      = worldPos;  // MC uses blockPos for world light/sky queries — must be world
        this.randomSeedPos = localPos;  // random seed stays local for consistent AO
        this.blockState    = state;
        this.localMap      = localMap;
        this.localBlockEntities = blockEntities == null ? Map.of() : blockEntities;
        this.localPos      = localPos;
        this.localData     = null; // pooled, last frame's cell must not leak in
        return this;
    }

    // world pos the caller asked about → the cell it actually is in our grid
    private BlockPos.MutableBlockPos toLocal(BlockPos world) {
        return probe.set(
            localPos.getX() + world.getX() - blockPos.getX(),
            localPos.getY() + world.getY() - blockPos.getY(),
            localPos.getZ() + world.getZ() - blockPos.getZ());
    }

    public long kenderNeighbourSignature() {
        long hash = 0xcbf29ce484222325L;
        // Create tests for a blocker one cell in front of each connected-texture neighbour,
        // including the diagonal neighbours. Those queries reach all eight corners.
        for (int dx = -1; dx <= 1; dx++)
            for (int dy = -1; dy <= 1; dy++)
                for (int dz = -1; dz <= 1; dz++) {
                    probe.set(localPos.getX() + dx, localPos.getY() + dy, localPos.getZ() + dz);
                    BlockState state = localMap.get(probe);
                    hash = mix(hash, state == null ? 0 : net.minecraft.world.level.block.Block.getId(state));
                    if (CREATE_LOADED) {
                        BlockEntity entity = localBlockEntities.get(probe);
                        hash = mix(hash, com.koper.koper_lib.compat.create.KontraMultiSniffer.controllerHash(entity));
                        hash = mix(hash, com.koper.koper_lib.compat.create.CreateClientBlockEntityUpdates.copycatMaterialId(entity));
                    }
                }
        return hash;
    }

    private static long mix(long hash, long value) {
        return (hash ^ value) * 0x100000001b3L;
    }

    @Override
    public BlockPos kenderWorldPos() { return blockPos; }

    @Override
    public BlockState getBlockState(BlockPos neighborWorld) {
        BlockPos.MutableBlockPos neighborLocal = toLocal(neighborWorld);
        if (neighborLocal.equals(localPos)) return blockState;
        return localMap.getOrDefault(neighborLocal, Blocks.AIR.defaultBlockState());
    }

    // MovingBlockRenderState hardcodes `return null` here — pistons push dumb blocks, so vanilla
    // never needed it. create asks exactly this to find out whether the tank next door is part of
    // its own multiblock (ConnectivityHandler.isConnected → getBlockEntity → getController), got
    // null every single time, and concluded every tank stands alone. that is the four separate
    // lids on a 2x2 and the wrong wall sprite. it costs one map lookup to tell it the truth.
    @Override
    public BlockEntity getBlockEntity(BlockPos neighborWorld) {
        return localBlockEntities.get(toLocal(neighborWorld));
    }

    // the vanilla answer is white while biome is unset, and the giant bake never sets it
    @Override
    public int getBlockTint(BlockPos worldPos, net.minecraft.world.level.ColorResolver resolver) {
        var level = net.minecraft.client.Minecraft.getInstance().level;
        if (level == null) return super.getBlockTint(worldPos, resolver);
        return level.getBlockTint(worldPos, resolver);
    }
}
