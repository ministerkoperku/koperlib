package com.koper.koper_lib.api.khysics.blockentity;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class KhysBlockEntityUpdatesTest {
    @BeforeAll static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test void clientReceiverProcessesNetworkDataInsteadOfWorldRestore() {
        var updates = new KhysBlockEntityUpdates();
        updates.register(TestEntity.class, TestEntity::receive);
        var entity = new TestEntity();
        updates.apply(entity, payload(7));
        assertEquals(7, entity.received);
        assertEquals(0, entity.restored);
    }

    @Test void unregisteredBlockEntityKeepsItsNormalComponentLoad() {
        var entity = new TestEntity();
        new KhysBlockEntityUpdates().apply(entity, payload(9));
        assertEquals(9, entity.restored);
        assertEquals(0, entity.received);
    }

    @Test void nearestRegisteredClassWinsRegardlessOfRegistrationOrder() {
        var updates = new KhysBlockEntityUpdates();
        updates.register(DerivedEntity.class, (entity, input) -> entity.received = input.getIntOr("Value", 0) + 100);
        updates.register(TestEntity.class, TestEntity::receive);
        var derived = new DerivedEntity();
        updates.apply(derived, payload(7));
        assertEquals(107, derived.received);
        var base = new TestEntity();
        updates.apply(base, payload(7));
        assertEquals(7, base.received);
    }

    @Test void closedRegistrationCannotRemoveItsReplacementAndDuplicatesAreRejected() {
        var updates = new KhysBlockEntityUpdates();
        var old = updates.register(TestEntity.class, TestEntity::receive);
        assertThrows(IllegalStateException.class, () -> updates.register(TestEntity.class, TestEntity::receive));
        old.close();
        var fallback = new TestEntity();
        updates.apply(fallback, payload(3));
        assertEquals(3, fallback.restored);
        updates.register(TestEntity.class, (entity, input) -> entity.received = input.getIntOr("Value", 0) + 10);
        old.close();
        var replacement = new TestEntity();
        updates.apply(replacement, payload(3));
        assertEquals(13, replacement.received);
    }

    @Test void captureUsesNetworkDataAndAddsIdentityWithoutMutatingTheSourceTag() {
        var entity = new NetworkEntity();
        var captured = KhysBlockEntityUpdates.capture(entity, registries());
        assertTrue(captured.getBooleanOr("ForceMovement", false));
        assertFalse(captured.contains("SavedValue"));
        assertEquals("minecraft:chest", captured.getStringOr("id", ""));
        assertEquals(4, captured.getIntOr("x", 0));
        assertEquals(5, captured.getIntOr("y", 0));
        assertEquals(6, captured.getIntOr("z", 0));
        assertFalse(entity.networkTag.contains("id"));
        captured.putBoolean("ForceMovement", false);
        assertTrue(entity.networkTag.getBooleanOr("ForceMovement", false));
    }

    private static HolderLookup.Provider registries() {
        return HolderLookup.Provider.create(Stream.empty());
    }

    private static ValueInput payload(int value) {
        var tag = new CompoundTag();
        tag.putInt("Value", value);
        return TagValueInput.create(ProblemReporter.DISCARDING, registries(), tag);
    }

    private static class TestEntity extends BlockEntity {
        int received;
        int restored;
        TestEntity() { super(null, BlockPos.ZERO, null); }
        @Override public boolean isValidBlockState(BlockState state) { return true; }
        @Override protected void loadAdditional(ValueInput input) { restored = input.getIntOr("Value", 0); }
        void receive(ValueInput input) { received = input.getIntOr("Value", 0); }
    }

    private static final class DerivedEntity extends TestEntity {}

    private static final class NetworkEntity extends BlockEntity {
        final CompoundTag networkTag = new CompoundTag();
        NetworkEntity() {
            super(BlockEntityTypes.CHEST, new BlockPos(4, 5, 6), null);
            networkTag.putBoolean("ForceMovement", true);
        }
        @Override public boolean isValidBlockState(BlockState state) { return true; }
        @Override public CompoundTag getUpdateTag(HolderLookup.Provider registries) { return networkTag; }
        @Override protected void saveAdditional(net.minecraft.world.level.storage.ValueOutput output) {
            output.putInt("SavedValue", 42);
        }
    }

}
