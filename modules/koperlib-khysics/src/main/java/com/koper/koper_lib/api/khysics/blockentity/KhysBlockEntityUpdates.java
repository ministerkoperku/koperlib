package com.koper.koper_lib.api.khysics.blockentity;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/** Live block-entity transport, separate from save and initial snapshot hydration. */
public final class KhysBlockEntityUpdates {
    public interface Registration extends AutoCloseable {
        @Override void close();
    }

    private final ConcurrentHashMap<Class<?>, BiConsumer<BlockEntity, ValueInput>> receivers = new ConcurrentHashMap<>();

    /** Call on the server thread. Network writers may consume one-shot flags. */
    public static CompoundTag capture(BlockEntity entity, HolderLookup.Provider registries) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(registries, "registries");
        var tag = entity.getUpdateTag(registries).copy();
        tag.putString("id", Objects.requireNonNull(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()),
            "Unregistered block-entity type").toString());
        var pos = entity.getBlockPos();
        tag.putInt("x", pos.getX());
        tag.putInt("y", pos.getY());
        tag.putInt("z", pos.getZ());
        return tag;
    }

    /** Constructs a missing instance without save decoding. Attach its context before applying live data. */
    public static BlockEntity instantiate(CompoundTag tag, BlockPos pos, BlockState state) {
        Objects.requireNonNull(tag, "tag");
        Objects.requireNonNull(pos, "pos");
        Objects.requireNonNull(state, "state");
        var id = Identifier.tryParse(tag.getStringOr("id", ""));
        if (id == null) return null;
        var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getValue(id);
        return type != null && type.isValid(state) ? type.create(pos, state) : null;
    }

    /** The most specific registered class receives updates; registration order does not change dispatch. */
    public <T extends BlockEntity> Registration register(Class<T> type, BiConsumer<T, ValueInput> receiver) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(receiver, "receiver");
        BiConsumer<BlockEntity, ValueInput> adapter = (entity, input) -> receiver.accept(type.cast(entity), input);
        if (receivers.putIfAbsent(type, adapter) != null)
            throw new IllegalStateException("A block-entity update receiver already owns " + type.getName());
        return () -> receivers.remove(type, adapter);
    }

    /** Call on the client thread. Receivers run outside registry mutation and may unregister themselves. */
    public void apply(BlockEntity entity, ValueInput input) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(input, "input");
        for (Class<?> type = entity.getClass(); type != null; type = type.getSuperclass()) {
            var receiver = receivers.get(type);
            if (receiver != null) {
                receiver.accept(entity, input);
                return;
            }
        }
        entity.loadWithComponents(input);
    }
}
